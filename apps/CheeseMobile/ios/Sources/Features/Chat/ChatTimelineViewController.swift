import CheeseIMSDK
import UIKit

/// 聊天时间线 UIKit 控制器（对齐 §4.1 与 R09）。
/// - 使用 `UICollectionView` + `UICollectionViewDiffableDataSource`，以稳定 `localID` 作为行标识；
/// - 向上分页前保存首个可见项的 `localID` 与相对视口 Y 偏移，快照布局完成后精确恢复；
/// - 用户距底 ≤ 80pt 且未拖动时自动跟随新消息，否则显示「新消息」悬浮按钮；
/// - 内存窗口上限 200 条，优先裁剪远离视口的一侧。
@MainActor
public final class ChatTimelineViewController: UIViewController, UICollectionViewDelegate {
    public static let maxWindowSize = 200
    public static let autoFollowThreshold: CGFloat = 80

    private enum Section: Sendable {
        case main
    }

    public var onLoadOlder: (() -> Void)?
    public var currentUserID: String

    private var messagesByID: [String: MessageItem] = [:]
    private var orderedIDs: [String] = []
    private var pendingAnchor: (localID: String, offsetY: CGFloat)?
    private var hasUnreadBelowFold = false
    private var isUserDragging = false

    private lazy var collectionView: UICollectionView = {
        var listConfig = UICollectionLayoutListConfiguration(appearance: .plain)
        listConfig.showsSeparators = false
        listConfig.backgroundColor = .clear
        let layout = UICollectionViewCompositionalLayout.list(using: listConfig)
        let cv = UICollectionView(frame: .zero, collectionViewLayout: layout)
        cv.translatesAutoresizingMaskIntoConstraints = false
        cv.backgroundColor = .clear
        cv.keyboardDismissMode = .interactive
        cv.alwaysBounceVertical = true
        cv.delegate = self
        return cv
    }()

    private lazy var newMessagesButton: UIButton = {
        var config = UIButton.Configuration.filled()
        config.title = "新消息"
        config.image = UIImage(systemName: "arrow.down")
        config.imagePadding = 6
        config.baseBackgroundColor = CheeseMobileTheme.accentUI
        config.baseForegroundColor = CheeseMobileTheme.onAccentUI
        config.cornerStyle = .capsule
        let button = UIButton(configuration: config)
        button.translatesAutoresizingMaskIntoConstraints = false
        button.isHidden = true
        button.accessibilityLabel = "滚动到最新消息"
        button.addTarget(self, action: #selector(handleScrollToBottomTap), for: .touchUpInside)
        return button
    }()

    private var dataSource: UICollectionViewDiffableDataSource<Section, String>!

    public init(currentUserID: String) {
        self.currentUserID = currentUserID
        super.init(nibName: nil, bundle: nil)
    }

    @available(*, unavailable)
    required init?(coder: NSCoder) {
        fatalError("init(coder:) has not been implemented")
    }

    public override func viewDidLoad() {
        super.viewDidLoad()
        view.backgroundColor = .systemBackground
        setupViews()
        configureDataSource()
    }

    private func setupViews() {
        view.addSubview(collectionView)
        view.addSubview(newMessagesButton)
        NSLayoutConstraint.activate([
            collectionView.topAnchor.constraint(equalTo: view.topAnchor),
            collectionView.leadingAnchor.constraint(equalTo: view.leadingAnchor),
            collectionView.trailingAnchor.constraint(equalTo: view.trailingAnchor),
            collectionView.bottomAnchor.constraint(equalTo: view.bottomAnchor),

            newMessagesButton.trailingAnchor.constraint(equalTo: view.trailingAnchor, constant: -16),
            newMessagesButton.bottomAnchor.constraint(equalTo: view.safeAreaLayoutGuide.bottomAnchor, constant: -12),
            newMessagesButton.heightAnchor.constraint(greaterThanOrEqualToConstant: CheeseMobileTheme.minTouchTarget),
        ])
    }

    private func configureDataSource() {
        let cellRegistration = UICollectionView.CellRegistration<UICollectionViewListCell, String> { [weak self] cell, _, localID in
            guard let self, let item = self.messagesByID[localID] else { return }
            self.configureCell(cell, with: item)
        }

        dataSource = UICollectionViewDiffableDataSource<Section, String>(collectionView: collectionView) { collectionView, indexPath, localID in
            collectionView.dequeueConfiguredReusableCell(using: cellRegistration, for: indexPath, item: localID)
        }
    }

    private func configureCell(_ cell: UICollectionViewListCell, with item: MessageItem) {
        let isOutgoing = item.senderID == currentUserID
        var content = cell.defaultContentConfiguration()
        content.text = item.displayText
        content.textProperties.numberOfLines = 0
        content.textProperties.font = .preferredFont(forTextStyle: .body)
        content.textProperties.color = CheeseMobileTheme.primaryInkUI
        content.secondaryText = Self.statusLabel(for: item, isOutgoing: isOutgoing)
        content.secondaryTextProperties.font = .preferredFont(forTextStyle: .caption2)
        content.secondaryTextProperties.color = item.deliveryState == .failed
            ? .systemRed
            : CheeseMobileTheme.secondaryInkUI
        content.directionalLayoutMargins = NSDirectionalEdgeInsets(
            top: 8,
            leading: isOutgoing ? 56 : 16,
            bottom: 8,
            trailing: isOutgoing ? 16 : 56
        )
        cell.contentConfiguration = content

        // 消息气泡使用实色背景，避免透明材质影响可读性与滚动帧率。
        var background = UIBackgroundConfiguration.listCell()
        background.backgroundColor = isOutgoing
            ? CheeseMobileTheme.outgoingBubbleUI
            : CheeseMobileTheme.incomingBubbleUI
        background.strokeColor = isOutgoing
            ? CheeseMobileTheme.outgoingBubbleBorderUI
            : CheeseMobileTheme.incomingBubbleBorderUI
        background.strokeWidth = 0.75
        background.cornerRadius = 14
        background.backgroundInsets = NSDirectionalEdgeInsets(
            top: 4,
            leading: isOutgoing ? 48 : 12,
            bottom: 4,
            trailing: isOutgoing ? 12 : 48
        )
        cell.backgroundConfiguration = background
    }

    /// 合并最新消息窗口，保持稳定 `localID` 与 200 条上限裁剪。
    public func applyMessages(_ items: [MessageItem], preservingAnchor: Bool = false) {
        let wasNearBottom = distanceFromBottom() <= Self.autoFollowThreshold && !isUserDragging
        if preservingAnchor {
            captureTopVisibleAnchor()
        }

        let previousCount = orderedIDs.count
        var changedIDs: [String] = []
        for item in items {
            if let existing = messagesByID[item.localID], existing != item {
                changedIDs.append(item.localID)
            }
            messagesByID[item.localID] = item
        }

        var mergedIDs = items.map(\.localID)
        // 超过窗口上限 200 条时优先裁剪远离视口的一侧。
        if mergedIDs.count > Self.maxWindowSize {
            if preservingAnchor {
                mergedIDs = Array(mergedIDs.prefix(Self.maxWindowSize))
            } else {
                mergedIDs = Array(mergedIDs.suffix(Self.maxWindowSize))
            }
            let keepSet = Set(mergedIDs)
            messagesByID = messagesByID.filter { keepSet.contains($0.key) }
        }
        orderedIDs = mergedIDs

        var snapshot = NSDiffableDataSourceSnapshot<Section, String>()
        snapshot.appendSections([.main])
        snapshot.appendItems(orderedIDs, toSection: .main)
        let validReconfigures = changedIDs.filter { orderedIDs.contains($0) }
        if !validReconfigures.isEmpty {
            snapshot.reconfigureItems(validReconfigures)
        }

        dataSource.apply(snapshot, animatingDifferences: false) { [weak self] in
            guard let self else { return }
            self.collectionView.layoutIfNeeded()
            if preservingAnchor {
                self.restoreTopVisibleAnchor()
            } else if wasNearBottom {
                self.scrollToBottom(animated: false)
            } else if self.orderedIDs.count > previousCount {
                self.hasUnreadBelowFold = true
                self.newMessagesButton.isHidden = false
            }
        }
    }

    /// 捕获首个可见消息 `localID` 及其相对视口的 Y 偏移。
    public func captureTopVisibleAnchor() {
        let visiblePaths = collectionView.indexPathsForVisibleItems.sorted()
        guard let firstPath = visiblePaths.first,
              let localID = dataSource.itemIdentifier(for: firstPath),
              let attrs = collectionView.layoutAttributesForItem(at: firstPath) else {
            return
        }
        let offsetY = attrs.frame.minY - collectionView.contentOffset.y
        pendingAnchor = (localID: localID, offsetY: offsetY)
    }

    /// 在快照布局完成后恢复锚点；锚点被删除时回退至最近的存活邻居。
    public func restoreTopVisibleAnchor() {
        guard let anchor = pendingAnchor else { return }
        pendingAnchor = nil
        let targetID: String?
        if let idx = dataSource.indexPath(for: anchor.localID) {
            targetID = dataSource.itemIdentifier(for: idx)
        } else {
            targetID = orderedIDs.first
        }
        guard let id = targetID,
              let indexPath = dataSource.indexPath(for: id),
              let attrs = collectionView.layoutAttributesForItem(at: indexPath) else {
            return
        }
        let targetOffsetY = max(-collectionView.adjustedContentInset.top, attrs.frame.minY - anchor.offsetY)
        collectionView.setContentOffset(CGPoint(x: collectionView.contentOffset.x, y: targetOffsetY), animated: false)
    }

    public func scrollToBottom(animated: Bool) {
        guard let lastID = orderedIDs.last,
              let indexPath = dataSource.indexPath(for: lastID) else { return }
        collectionView.scrollToItem(at: indexPath, at: .bottom, animated: animated)
        hasUnreadBelowFold = false
        newMessagesButton.isHidden = true
    }

    private func distanceFromBottom() -> CGFloat {
        let visibleBottom = collectionView.contentOffset.y + collectionView.bounds.height - collectionView.adjustedContentInset.bottom
        return max(0, collectionView.contentSize.height - visibleBottom)
    }

    @objc private func handleScrollToBottomTap() {
        scrollToBottom(animated: !UIAccessibility.isReduceMotionEnabled)
    }

    public func scrollViewWillBeginDragging(_ scrollView: UIScrollView) {
        isUserDragging = true
    }

    public func scrollViewDidEndDragging(_ scrollView: UIScrollView, willDecelerate decelerate: Bool) {
        if !decelerate {
            isUserDragging = false
        }
    }

    public func scrollViewDidEndDecelerating(_ scrollView: UIScrollView) {
        isUserDragging = false
    }

    public func scrollViewDidScroll(_ scrollView: UIScrollView) {
        if scrollView.contentOffset.y <= -scrollView.adjustedContentInset.top + 40, isUserDragging {
            onLoadOlder?()
        }
        if distanceFromBottom() <= Self.autoFollowThreshold {
            hasUnreadBelowFold = false
            newMessagesButton.isHidden = true
        }
    }

    private static func statusLabel(for item: MessageItem, isOutgoing: Bool) -> String? {
        if item.revoked { return nil }
        guard isOutgoing else { return nil }
        switch item.deliveryState {
        case .queued: return "排队中"
        case .sending: return "发送中"
        case .brokerAccepted: return "已受理"
        case .pendingConfirm: return "待确认"
        case .sent: return "已发送"
        case .delivered: return "已送达"
        case .read: return "已读"
        case .failed: return item.failureReason ?? "发送失败"
        }
    }
}
