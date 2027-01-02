// Local ambient declarations for VS Code 1.90+ Extension Host API.
// Used when @types/vscode is not installed in the offline workspace.
// Remove or keep subordinate if @types/vscode is installed later.

declare module "vscode" {
  export interface Disposable {
    dispose(): unknown;
  }

  export class Disposable {
    static from(...disposableLikes: Array<{ dispose(): unknown }>): Disposable;
    constructor(callOnDispose: () => unknown);
    dispose(): unknown;
  }

  export interface Event<T> {
    (
      listener: (e: T) => unknown,
      thisArgs?: unknown,
      disposables?: Disposable[]
    ): Disposable;
  }

  export class EventEmitter<T> {
    event: Event<T>;
    fire(data: T): void;
    dispose(): void;
  }

  export interface CancellationToken {
    readonly isCancellationRequested: boolean;
    readonly onCancellationRequested: Event<unknown>;
  }

  export class Uri {
    static parse(value: string, strict?: boolean): Uri;
    static file(path: string): Uri;
    static joinPath(base: Uri, ...pathSegments: string[]): Uri;
    static from(components: {
      scheme: string;
      authority?: string;
      path?: string;
      query?: string;
      fragment?: string;
    }): Uri;

    readonly scheme: string;
    readonly authority: string;
    readonly path: string;
    readonly query: string;
    readonly fragment: string;
    readonly fsPath: string;
    with(change: {
      scheme?: string;
      authority?: string;
      path?: string;
      query?: string;
      fragment?: string;
    }): Uri;
    toString(skipEncoding?: boolean): string;
    toJSON(): unknown;
  }

  export class Position {
    readonly line: number;
    readonly character: number;
    constructor(line: number, character: number);
    isBefore(other: Position): boolean;
    isBeforeOrEqual(other: Position): boolean;
    isAfter(other: Position): boolean;
    isAfterOrEqual(other: Position): boolean;
    isEqual(other: Position): boolean;
    compareTo(other: Position): number;
    translate(lineDelta?: number, characterDelta?: number): Position;
    with(line?: number, character?: number): Position;
  }

  export class Range {
    readonly start: Position;
    readonly end: Position;
    readonly isEmpty: boolean;
    readonly isSingleLine: boolean;
    constructor(start: Position, end: Position);
    constructor(
      startLine: number,
      startCharacter: number,
      endLine: number,
      endCharacter: number
    );
    contains(positionOrRange: Position | Range): boolean;
    isEqual(other: Range): boolean;
    intersection(range: Range): Range | undefined;
    union(other: Range): Range;
    with(start?: Position, end?: Position): Range;
  }

  export class Selection extends Range {
    readonly anchor: Position;
    readonly active: Position;
    readonly isReversed: boolean;
    constructor(anchor: Position, active: Position);
    constructor(
      anchorLine: number,
      anchorCharacter: number,
      activeLine: number,
      activeCharacter: number
    );
  }

  export class ThemeColor {
    readonly id: string;
    constructor(id: string);
  }

  export class ThemeIcon {
    static readonly File: ThemeIcon;
    static readonly Folder: ThemeIcon;
    readonly id: string;
    readonly color?: ThemeColor;
    constructor(id: string, color?: ThemeColor);
  }

  export enum ViewColumn {
    Active = -1,
    Beside = -2,
    One = 1,
    Two = 2,
    Three = 3,
    Four = 4,
    Five = 5,
    Six = 6,
    Seven = 7,
    Eight = 8,
    Nine = 9,
  }

  export enum TextEditorRevealType {
    Default = 0,
    InCenter = 1,
    InCenterIfOutsideViewport = 2,
    AtTop = 3,
  }

  export enum ConfigurationTarget {
    Global = 1,
    Workspace = 2,
    WorkspaceFolder = 3,
  }

  export enum StatusBarAlignment {
    Left = 1,
    Right = 2,
  }

  export interface SecretStorageChangeEvent {
    readonly key: string;
  }

  export interface SecretStorage {
    get(key: string): Thenable<string | undefined>;
    store(key: string, value: string): Thenable<void>;
    delete(key: string): Thenable<void>;
    readonly onDidChange: Event<SecretStorageChangeEvent>;
  }

  export interface Memento {
    keys(): readonly string[];
    get<T>(key: string): T | undefined;
    get<T>(key: string, defaultValue: T): T;
    update(key: string, value: unknown): Thenable<void>;
  }

  export interface ExtensionContext {
    readonly subscriptions: Array<{ dispose(): unknown }>;
    readonly workspaceState: Memento;
    readonly globalState: Memento & { setKeysForSync(keys: readonly string[]): void };
    readonly secrets: SecretStorage;
    readonly extensionUri: Uri;
    readonly extensionPath: string;
    readonly storageUri: Uri | undefined;
    readonly globalStorageUri: Uri;
    readonly logUri: Uri;
    readonly extensionMode: number;
    readonly extension: Extension<unknown>;
    asAbsolutePath(relativePath: string): string;
  }

  export interface Extension<T> {
    readonly id: string;
    readonly extensionUri: Uri;
    readonly extensionPath: string;
    readonly isActive: boolean;
    readonly packageJSON: unknown;
    readonly exports: T;
    activate(): Thenable<T>;
  }

  export interface WebviewOptions {
    enableScripts?: boolean;
    enableForms?: boolean;
    enableCommandUris?: boolean | readonly string[];
    localResourceRoots?: readonly Uri[];
  }

  export interface Webview {
    options: WebviewOptions;
    html: string;
    readonly onDidReceiveMessage: Event<unknown>;
    postMessage(message: unknown): Thenable<boolean>;
    asWebviewUri(localResource: Uri): Uri;
    readonly cspSource: string;
  }

  export interface WebviewViewBadge {
    readonly tooltip: string;
    readonly value: number;
  }

  export interface WebviewView {
    readonly viewType: string;
    readonly webview: Webview;
    readonly onDidDispose: Event<void>;
    readonly visible: boolean;
    readonly onDidChangeVisibility: Event<void>;
    title?: string;
    description?: string;
    badge?: WebviewViewBadge;
    show(preserveFocus?: boolean): void;
  }

  export interface WebviewViewResolveContext<T = unknown> {
    readonly state: T | undefined;
  }

  export interface WebviewViewProvider {
    resolveWebviewView(
      webviewView: WebviewView,
      context: WebviewViewResolveContext,
      token: CancellationToken
    ): Thenable<void> | void;
  }

  export interface WebviewPanelOnDidChangeViewStateEvent {
    readonly webviewPanel: WebviewPanel;
  }

  export interface WebviewPanelOptions {
    enableFindWidget?: boolean;
    retainContextWhenHidden?: boolean;
  }

  export interface WebviewPanel {
    readonly viewType: string;
    title: string;
    iconPath?: Uri | { light: Uri; dark: Uri } | ThemeIcon;
    readonly webview: Webview;
    readonly options: WebviewPanelOptions;
    readonly viewColumn: ViewColumn | undefined;
    readonly active: boolean;
    readonly visible: boolean;
    readonly onDidChangeViewState: Event<WebviewPanelOnDidChangeViewStateEvent>;
    readonly onDidDispose: Event<void>;
    reveal(viewColumn?: ViewColumn, preserveFocus?: boolean): void;
    dispose(): unknown;
  }

  export interface OutputChannel {
    readonly name: string;
    append(value: string): void;
    appendLine(value: string): void;
    replace(value: string): void;
    clear(): void;
    show(preserveFocus?: boolean): void;
    hide(): void;
    dispose(): void;
  }

  export interface TextDocument {
    readonly uri: Uri;
    readonly fileName: string;
    readonly isUntitled: boolean;
    readonly languageId: string;
    readonly version: number;
    readonly isDirty: boolean;
    readonly isClosed: boolean;
    readonly lineCount: number;
    getText(range?: Range): string;
    lineAt(line: number): { readonly text: string; readonly range: Range };
    save(): Thenable<boolean>;
  }

  export interface TextEditorDecorationType {
    readonly key: string;
    dispose(): void;
  }

  export interface DecorationRenderOptions {
    isWholeLine?: boolean;
    backgroundColor?: string | ThemeColor;
    border?: string;
    overviewRulerColor?: string | ThemeColor;
    after?: { contentText?: string; color?: string | ThemeColor };
  }

  export interface TextEditor {
    readonly document: TextDocument;
    selection: Selection;
    selections: readonly Selection[];
    readonly visibleRanges: readonly Range[];
    readonly viewColumn: ViewColumn | undefined;
    revealRange(range: Range, revealType?: TextEditorRevealType): void;
    setDecorations(
      decorationType: TextEditorDecorationType,
      rangesOrOptions: readonly Range[]
    ): void;
  }

  export interface WorkspaceFolder {
    readonly uri: Uri;
    readonly name: string;
    readonly index: number;
  }

  export interface WorkspaceConfiguration {
    get<T>(section: string): T | undefined;
    get<T>(section: string, defaultValue: T): T;
    has(section: string): boolean;
    inspect<T>(section: string):
      | {
          key: string;
          defaultValue?: T;
          globalValue?: T;
          workspaceValue?: T;
          workspaceFolderValue?: T;
        }
      | undefined;
    update(
      section: string,
      value: unknown,
      configurationTarget?: ConfigurationTarget | boolean | null
    ): Thenable<void>;
  }

  export interface ConfigurationChangeEvent {
    affectsConfiguration(section: string, scope?: Uri | WorkspaceFolder): boolean;
  }

  export interface TextDocumentContentProvider {
    readonly onDidChange?: Event<Uri>;
    provideTextDocumentContent(
      uri: Uri,
      token: CancellationToken
    ): string | Thenable<string | null | undefined> | null | undefined;
  }

  export interface QuickPickItem {
    label: string;
    description?: string;
    detail?: string;
    picked?: boolean;
    alwaysShow?: boolean;
  }

  export interface QuickPickOptions {
    title?: string;
    placeHolder?: string;
    matchOnDescription?: boolean;
    matchOnDetail?: boolean;
    canPickMany?: boolean;
    ignoreFocusOut?: boolean;
  }

  export interface InputBoxOptions {
    title?: string;
    value?: string;
    prompt?: string;
    placeHolder?: string;
    password?: boolean;
    ignoreFocusOut?: boolean;
    validateInput?(
      value: string
    ): string | undefined | null | Thenable<string | undefined | null>;
  }

  export interface MessageOptions {
    modal?: boolean;
    detail?: string;
  }

  export interface OpenDialogOptions {
    defaultUri?: Uri;
    openLabel?: string;
    canSelectFiles?: boolean;
    canSelectFolders?: boolean;
    canSelectMany?: boolean;
    filters?: { [name: string]: string[] };
    title?: string;
  }

  export interface SaveDialogOptions {
    defaultUri?: Uri;
    saveLabel?: string;
    filters?: { [name: string]: string[] };
    title?: string;
  }

  export interface WindowState {
    readonly focused: boolean;
  }

  export interface StatusBarItem {
    alignment: StatusBarAlignment;
    priority: number | undefined;
    text: string;
    tooltip: string | undefined;
    command: string | undefined;
    show(): void;
    hide(): void;
    dispose(): void;
  }

  export namespace window {
    export const activeTextEditor: TextEditor | undefined;
    export const state: WindowState;
    export const onDidChangeActiveTextEditor: Event<TextEditor | undefined>;
    export const onDidChangeWindowState: Event<WindowState>;

    export function registerWebviewViewProvider(
      viewId: string,
      provider: WebviewViewProvider,
      options?: { readonly webviewOptions?: { readonly retainContextWhenHidden?: boolean } }
    ): Disposable;

    export function createWebviewPanel(
      viewType: string,
      title: string,
      showOptions: ViewColumn | { readonly viewColumn: ViewColumn; readonly preserveFocus?: boolean },
      options?: WebviewPanelOptions & WebviewOptions
    ): WebviewPanel;

    export function createOutputChannel(name: string): OutputChannel;
    export function createStatusBarItem(
      alignment?: StatusBarAlignment,
      priority?: number
    ): StatusBarItem;
    export function createTextEditorDecorationType(
      options: DecorationRenderOptions
    ): TextEditorDecorationType;

    export function showInformationMessage<T extends string>(
      message: string,
      ...items: T[]
    ): Thenable<T | undefined>;
    export function showInformationMessage<T extends string>(
      message: string,
      options: MessageOptions,
      ...items: T[]
    ): Thenable<T | undefined>;
    export function showWarningMessage<T extends string>(
      message: string,
      ...items: T[]
    ): Thenable<T | undefined>;
    export function showWarningMessage<T extends string>(
      message: string,
      options: MessageOptions,
      ...items: T[]
    ): Thenable<T | undefined>;
    export function showErrorMessage<T extends string>(
      message: string,
      ...items: T[]
    ): Thenable<T | undefined>;
    export function showErrorMessage<T extends string>(
      message: string,
      options: MessageOptions,
      ...items: T[]
    ): Thenable<T | undefined>;

    export function showQuickPick<T extends QuickPickItem>(
      items: readonly T[] | Thenable<readonly T[]>,
      options: QuickPickOptions & { canPickMany: true },
      token?: CancellationToken
    ): Thenable<T[] | undefined>;
    export function showQuickPick<T extends QuickPickItem>(
      items: readonly T[] | Thenable<readonly T[]>,
      options?: QuickPickOptions,
      token?: CancellationToken
    ): Thenable<T | undefined>;

    export function showOpenDialog(
      options?: OpenDialogOptions
    ): Thenable<Uri[] | undefined>;

    export function showSaveDialog(
      options?: SaveDialogOptions
    ): Thenable<Uri | undefined>;

    export function showInputBox(
      options?: InputBoxOptions,
      token?: CancellationToken
    ): Thenable<string | undefined>;

    export function showTextDocument(
      document: TextDocument,
      options?: {
        viewColumn?: ViewColumn;
        preserveFocus?: boolean;
        preview?: boolean;
        selection?: Range;
      }
    ): Thenable<TextEditor>;
    export function showTextDocument(
      uri: Uri,
      options?: {
        viewColumn?: ViewColumn;
        preserveFocus?: boolean;
        preview?: boolean;
        selection?: Range;
      }
    ): Thenable<TextEditor>;
  }

  export namespace workspace {
    export const workspaceFolders: readonly WorkspaceFolder[] | undefined;
    export const isTrusted: boolean;
    export const onDidGrantWorkspaceTrust: Event<void>;
    export const onDidChangeWorkspaceFolders: Event<{
      readonly added: readonly WorkspaceFolder[];
      readonly removed: readonly WorkspaceFolder[];
    }>;
    export const onDidChangeConfiguration: Event<ConfigurationChangeEvent>;
    export const onDidChangeTextDocument: Event<{
      readonly document: TextDocument;
    }>;
    export const onDidCloseTextDocument: Event<TextDocument>;

    export function getConfiguration(
      section?: string,
      scope?: Uri | WorkspaceFolder | null
    ): WorkspaceConfiguration;
    export function getWorkspaceFolder(uri: Uri): WorkspaceFolder | undefined;
    export function asRelativePath(
      pathOrUri: string | Uri,
      includeWorkspaceFolder?: boolean
    ): string;
    export function openTextDocument(uri: Uri): Thenable<TextDocument>;
    export function openTextDocument(options?: {
      language?: string;
      content?: string;
    }): Thenable<TextDocument>;
    export function registerTextDocumentContentProvider(
      scheme: string,
      provider: TextDocumentContentProvider
    ): Disposable;
  }

  export namespace commands {
    export function registerCommand(
      command: string,
      callback: (...args: unknown[]) => unknown,
      thisArg?: unknown
    ): Disposable;
    export function executeCommand<T = unknown>(
      command: string,
      ...rest: unknown[]
    ): Thenable<T>;
  }

  export namespace extensions {
    export function getExtension<T = unknown>(extensionId: string): Extension<T> | undefined;
  }

  export namespace env {
    export const clipboard: {
      readText(): Thenable<string>;
      writeText(value: string): Thenable<void>;
    };
    export function openExternal(target: Uri): Thenable<boolean>;
  }
}
