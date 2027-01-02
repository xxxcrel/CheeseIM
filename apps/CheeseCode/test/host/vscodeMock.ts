import * as path from "node:path";
import * as fs from "node:fs";
import { vi } from "vitest";

export class Disposable {
  private readonly fn: () => unknown;
  private disposed = false;

  constructor(callOnDispose: () => unknown) {
    this.fn = callOnDispose;
  }

  static from(...disposables: Array<{ dispose(): unknown }>): Disposable {
    return new Disposable(() => {
      for (const d of disposables) {
        d.dispose();
      }
    });
  }

  dispose(): void {
    if (this.disposed) return;
    this.disposed = true;
    this.fn();
  }
}

export class EventEmitter<T> {
  private listeners: Array<(e: T) => unknown> = [];

  event = (listener: (e: T) => unknown): Disposable => {
    this.listeners.push(listener);
    return new Disposable(() => {
      this.listeners = this.listeners.filter((l) => l !== listener);
    });
  };

  fire(data: T): void {
    for (const listener of [...this.listeners]) {
      listener(data);
    }
  }

  dispose(): void {
    this.listeners = [];
  }
}

export class Position {
  constructor(
    public readonly line: number,
    public readonly character: number,
  ) {}

  isEqual(other: Position): boolean {
    return this.line === other.line && this.character === other.character;
  }
}

export class Range {
  public readonly start: Position;
  public readonly end: Position;

  constructor(
    startLineOrPos: number | Position,
    startCharOrEndPos: number | Position,
    endLine?: number,
    endChar?: number,
  ) {
    if (typeof startLineOrPos === "number" && typeof startCharOrEndPos === "number") {
      this.start = new Position(startLineOrPos, startCharOrEndPos);
      this.end = new Position(endLine ?? startLineOrPos, endChar ?? startCharOrEndPos);
    } else {
      this.start = startLineOrPos as Position;
      this.end = startCharOrEndPos as Position;
    }
  }

  get isEmpty(): boolean {
    return this.start.line === this.end.line && this.start.character === this.end.character;
  }
}

export class Selection extends Range {
  public readonly anchor: Position;
  public readonly active: Position;

  constructor(
    anchorLine: number,
    anchorCharacter: number,
    activeLine: number,
    activeCharacter: number,
  ) {
    const reversed =
      activeLine < anchorLine ||
      (activeLine === anchorLine && activeCharacter < anchorCharacter);
    if (reversed) {
      super(activeLine, activeCharacter, anchorLine, anchorCharacter);
    } else {
      super(anchorLine, anchorCharacter, activeLine, activeCharacter);
    }
    this.anchor = new Position(anchorLine, anchorCharacter);
    this.active = new Position(activeLine, activeCharacter);
  }
}

export class Uri {
  readonly scheme: string;
  readonly authority: string;
  readonly path: string;
  readonly query: string;
  readonly fragment: string;

  constructor(parts: {
    scheme: string;
    authority?: string;
    path?: string;
    query?: string;
    fragment?: string;
  }) {
    this.scheme = parts.scheme;
    this.authority = parts.authority ?? "";
    this.path = parts.path ?? "";
    this.query = parts.query ?? "";
    this.fragment = parts.fragment ?? "";
  }

  get fsPath(): string {
    return this.path;
  }

  toString(): string {
    const auth = this.authority ? `//${this.authority}` : this.scheme === "file" ? "//" : "";
    const q = this.query ? `?${this.query}` : "";
    const f = this.fragment ? `#${this.fragment}` : "";
    return `${this.scheme}:${auth}${this.path}${q}${f}`;
  }

  static file(fsPath: string): Uri {
    return new Uri({ scheme: "file", path: path.resolve(fsPath) });
  }

  static parse(value: string): Uri {
    const u = new URL(value);
    return new Uri({
      scheme: u.protocol.replace(/:$/, ""),
      authority: u.host,
      path: u.pathname,
      query: u.search.replace(/^\?/, ""),
      fragment: u.hash.replace(/^#/, ""),
    });
  }

  static from(components: {
    scheme: string;
    authority?: string;
    path?: string;
    query?: string;
    fragment?: string;
  }): Uri {
    return new Uri(components);
  }

  static joinPath(base: Uri, ...pathSegments: string[]): Uri {
    const joined = path.posix.join(base.path, ...pathSegments);
    return new Uri({
      scheme: base.scheme,
      authority: base.authority,
      path: joined,
      query: base.query,
      fragment: base.fragment,
    });
  }
}

export class ThemeIcon {
  constructor(
    public readonly id: string,
    public readonly color?: ThemeColor,
  ) {}
}

export class ThemeColor {
  constructor(public readonly id: string) {}
}

export enum ViewColumn {
  Active = -1,
  Beside = -2,
  One = 1,
  Two = 2,
  Three = 3,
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

export interface MockTextDocument {
  uri: Uri;
  languageId: string;
  version: number;
  isDirty: boolean;
  isUntitled: boolean;
  readonly lineCount: number;
  getText(range?: Range): string;
  lineAt(line: number): { text: string };
  setText(newText: string, markDirty?: boolean): void;
}

export function createMockTextDocument(options: {
  uri: Uri;
  text: string;
  languageId?: string;
  version?: number;
  isDirty?: boolean;
  isUntitled?: boolean;
}): MockTextDocument {
  let content = options.text;
  let version = options.version ?? 1;
  let isDirty = options.isDirty ?? false;

  const getLines = () => content.split(/\r?\n/);

  return {
    uri: options.uri,
    languageId: options.languageId ?? "typescript",
    get version() {
      return version;
    },
    set version(v: number) {
      version = v;
    },
    get isDirty() {
      return isDirty;
    },
    set isDirty(v: boolean) {
      isDirty = v;
    },
    isUntitled: options.isUntitled ?? false,
    get lineCount() {
      return getLines().length;
    },
    getText(range?: Range): string {
      if (!range) return content;
      const lines = getLines();
      const startOff = lineCharToOffset(lines, content, range.start.line, range.start.character);
      const endOff = lineCharToOffset(lines, content, range.end.line, range.end.character);
      return content.slice(startOff, endOff);
    },
    lineAt(line: number): { text: string } {
      const lines = getLines();
      return { text: lines[line] ?? "" };
    },
    setText(newText: string, markDirty = true): void {
      content = newText;
      version += 1;
      isDirty = markDirty;
    },
  };
}

function lineCharToOffset(lines: string[], _full: string, line: number, char: number): number {
  let offset = 0;
  for (let i = 0; i < line; i++) {
    offset += (lines[i]?.length ?? 0) + 1;
  }
  return offset + char;
}

export interface MockWebviewController {
  readonly viewType: string;
  readonly postedMessages: unknown[];
  webview: {
    options: Record<string, unknown>;
    html: string;
    cspSource: string;
    asWebviewUri: (uri: Uri) => Uri;
    postMessage: ReturnType<typeof vi.fn>;
    onDidReceiveMessage: (listener: (msg: unknown) => unknown) => Disposable;
  };
  fireMessage: (msg: unknown) => Promise<void>;
  getPostedByType: (type: string) => Array<Record<string, unknown>>;
  clearPosted: () => void;
}

export interface MockWebviewViewController extends MockWebviewController {
  visible: boolean;
  badge: { value: number; tooltip: string } | undefined;
  show: ReturnType<typeof vi.fn>;
  setVisible: (visible: boolean) => void;
  dispose: () => void;
  viewObject: Record<string, unknown>;
}

export interface MockWebviewPanelController extends MockWebviewController {
  title: string;
  active: boolean;
  visible: boolean;
  reveal: ReturnType<typeof vi.fn>;
  setViewState: (visible: boolean, active: boolean) => void;
  dispose: () => void;
  panelObject: Record<string, unknown>;
}

export interface MockOutputChannel {
  name: string;
  lines: string[];
  append: ReturnType<typeof vi.fn>;
  appendLine: ReturnType<typeof vi.fn>;
  replace: ReturnType<typeof vi.fn>;
  clear: ReturnType<typeof vi.fn>;
  show: ReturnType<typeof vi.fn>;
  hide: ReturnType<typeof vi.fn>;
  dispose: ReturnType<typeof vi.fn>;
}

export interface MockGitRepo {
  rootUri: Uri;
  state: {
    HEAD?: { commit?: string; name?: string };
    remotes: Array<{ name: string; fetchUrl?: string; pushUrl?: string }>;
    indexChanges: Array<{ uri: Uri; originalUri?: Uri; renameUri?: Uri }>;
    workingTreeChanges: Array<{ uri: Uri; originalUri?: Uri; renameUri?: Uri }>;
    mergeChanges: Array<{ uri: Uri; originalUri?: Uri; renameUri?: Uri }>;
  };
  show: (ref: string, filePath: string) => Promise<string>;
  log: (options?: { maxEntries?: number }) => Promise<Array<{ hash: string; message: string; authorDate?: Date }>>;
  getCommit: (ref: string) => Promise<{ hash: string; message: string; authorDate?: Date }>;
}

export interface MockGitApi {
  repositories: MockGitRepo[];
  getRepository: (uri: Uri) => MockGitRepo | null;
}

export function createVscodeHarness(initialConfig: Record<string, unknown> = {}) {
  const configValues = new Map<string, unknown>(Object.entries(initialConfig));
  const secretStore = new Map<string, string>();
  const globalStore = new Map<string, unknown>();
  const workspaceStore = new Map<string, unknown>();

  const secretChangeEmitter = new EventEmitter<{ key: string }>();
  const trustEmitter = new EventEmitter<void>();
  const configEmitter = new EventEmitter<{ affectsConfiguration: (section: string) => boolean }>();
  const docChangeEmitter = new EventEmitter<{ document: MockTextDocument }>();
  const docCloseEmitter = new EventEmitter<MockTextDocument>();
  const windowStateEmitter = new EventEmitter<{ focused: boolean; active: boolean }>();
  const activeEditorEmitter = new EventEmitter<unknown>();

  const contentProviders = new Map<string, { provideTextDocumentContent: (uri: Uri) => string | null | Promise<string | null> }>();
  const webviewViewProviders = new Map<string, { resolveWebviewView: (view: unknown, ctx: unknown, token: unknown) => unknown }>();
  const commandHandlers = new Map<string, (...args: unknown[]) => unknown>();
  const resolvedViews = new Map<string, MockWebviewViewController>();
  const panels: MockWebviewPanelController[] = [];
  const openDocs = new Map<string, MockTextDocument>();
  const outputChannels: MockOutputChannel[] = [];
  const openedEditors: Array<{
    document: MockTextDocument;
    selection?: Range;
    revealedRanges: Range[];
    decorations: Range[][];
  }> = [];

  let gitApi: MockGitApi | undefined = undefined;
  let clipboardText = "";
  let clipboardReadCount = 0;
  let clipboardWriteCount = 0;

  const setKeysForSync = vi.fn();

  const createMemento = (map: Map<string, unknown>, includeSync: boolean) => {
    const base = {
      keys: () => Array.from(map.keys()),
      get: <T>(key: string, defaultValue?: T): T | undefined =>
        map.has(key) ? (map.get(key) as T) : defaultValue,
      update: vi.fn(async (key: string, value: unknown) => {
        if (value === undefined) {
          map.delete(key);
        } else {
          map.set(key, value);
        }
      }),
    };
    if (includeSync) {
      return { ...base, setKeysForSync };
    }
    return base;
  };

  const secrets = {
    get: vi.fn(async (key: string) => secretStore.get(key)),
    store: vi.fn(async (key: string, value: string) => {
      secretStore.set(key, value);
      secretChangeEmitter.fire({ key });
    }),
    delete: vi.fn(async (key: string) => {
      secretStore.delete(key);
      secretChangeEmitter.fire({ key });
    }),
    onDidChange: secretChangeEmitter.event,
  };

  const workspace = {
    isTrusted: true,
    workspaceFolders: [] as Array<{ uri: Uri; name: string; index: number }>,
    onDidGrantWorkspaceTrust: trustEmitter.event,
    onDidChangeConfiguration: configEmitter.event,
    onDidChangeTextDocument: docChangeEmitter.event,
    onDidCloseTextDocument: docCloseEmitter.event,
    getConfiguration: vi.fn((section?: string) => ({
      get: <T>(key: string, defaultValue?: T): T => {
        const fullKey = section ? `${section}.${key}` : key;
        if (configValues.has(fullKey)) {
          return configValues.get(fullKey) as T;
        }
        return defaultValue as T;
      },
      update: vi.fn(async (key: string, value: unknown) => {
        const fullKey = section ? `${section}.${key}` : key;
        configValues.set(fullKey, value);
        configEmitter.fire({
          affectsConfiguration: (s: string) => fullKey === s || fullKey.startsWith(`${s}.`) || s.startsWith(`${fullKey}.`),
        });
      }),
    })),
    registerTextDocumentContentProvider: vi.fn((scheme: string, provider: { provideTextDocumentContent: (uri: Uri) => string | null | Promise<string | null> }) => {
      contentProviders.set(scheme, provider);
      return new Disposable(() => {
        contentProviders.delete(scheme);
      });
    }),
    openTextDocument: vi.fn(async (uriOrPath: Uri | string) => {
      const uri = typeof uriOrPath === "string" ? Uri.file(uriOrPath) : uriOrPath;
      const key = uri.toString();
      if (openDocs.has(key)) {
        return openDocs.get(key)!;
      }
      const provider = contentProviders.get(uri.scheme);
      if (provider) {
        const content = await provider.provideTextDocumentContent(uri);
        if (content === null || content === undefined) {
          throw new Error(`Content provider returned null for ${key}`);
        }
        const doc = createMockTextDocument({ uri, text: content, languageId: "typescript" });
        openDocs.set(key, doc);
        return doc;
      }
      if (uri.scheme === "file" && fs.existsSync(uri.fsPath)) {
        const text = fs.readFileSync(uri.fsPath, "utf8");
        const doc = createMockTextDocument({ uri, text, languageId: "typescript" });
        openDocs.set(key, doc);
        return doc;
      }
      throw new Error(`Cannot open text document: ${key}`);
    }),
  };

  const makeWebviewBase = (viewType: string) => {
    const receiveEmitter = new EventEmitter<unknown>();
    const postedMessages: unknown[] = [];
    const webview = {
      options: {} as Record<string, unknown>,
      html: "",
      cspSource: "https://mock-csp.vscode-cdn.net",
      asWebviewUri: (uri: Uri) =>
        Uri.from({ scheme: "https", authority: "mock-webview.vscode-cdn.net", path: uri.path }),
      postMessage: vi.fn(async (msg: unknown) => {
        postedMessages.push(msg);
        return true;
      }),
      onDidReceiveMessage: receiveEmitter.event,
    };
    return {
      viewType,
      postedMessages,
      webview,
      fireMessage: async (msg: unknown) => {
        receiveEmitter.fire(msg);
        await new Promise((r) => setTimeout(r, 0));
      },
      getPostedByType: (type: string) =>
        postedMessages.filter(
          (m) => typeof m === "object" && m !== null && (m as Record<string, unknown>).type === type,
        ) as Array<Record<string, unknown>>,
      clearPosted: () => {
        postedMessages.length = 0;
      },
      disposeReceive: () => receiveEmitter.dispose(),
    };
  };

  const window = {
    state: { focused: true, active: true },
    activeTextEditor: undefined as unknown,
    onDidChangeWindowState: windowStateEmitter.event,
    onDidChangeActiveTextEditor: activeEditorEmitter.event,
    registerWebviewViewProvider: vi.fn((viewId: string, provider: { resolveWebviewView: (view: unknown, ctx: unknown, token: unknown) => unknown }) => {
      webviewViewProviders.set(viewId, provider);
      return new Disposable(() => {
        webviewViewProviders.delete(viewId);
      });
    }),
    createWebviewPanel: vi.fn((viewType: string, title: string) => {
      const base = makeWebviewBase(viewType);
      const viewStateEmitter = new EventEmitter<{ webviewPanel: Record<string, unknown> }>();
      const disposeEmitter = new EventEmitter<void>();
      let active = true;
      let visible = true;
      let currentTitle = title;

      const panelObject: Record<string, unknown> = {
        viewType,
        get title() {
          return currentTitle;
        },
        set title(v: string) {
          currentTitle = v;
        },
        get active() {
          return active;
        },
        get visible() {
          return visible;
        },
        webview: base.webview,
        reveal: vi.fn(() => {
          visible = true;
          active = true;
          viewStateEmitter.fire({ webviewPanel: panelObject });
        }),
        onDidChangeViewState: viewStateEmitter.event,
        onDidDispose: disposeEmitter.event,
        dispose: () => {
          disposeEmitter.fire();
          disposeEmitter.dispose();
          viewStateEmitter.dispose();
          base.disposeReceive();
        },
      };

      const controller: MockWebviewPanelController = {
        viewType,
        postedMessages: base.postedMessages,
        webview: base.webview,
        fireMessage: base.fireMessage,
        getPostedByType: base.getPostedByType,
        clearPosted: base.clearPosted,
        get title() {
          return currentTitle;
        },
        get active() {
          return active;
        },
        get visible() {
          return visible;
        },
        reveal: panelObject.reveal as ReturnType<typeof vi.fn>,
        setViewState: (v: boolean, a: boolean) => {
          visible = v;
          active = a;
          viewStateEmitter.fire({ webviewPanel: panelObject });
        },
        dispose: () => {
          (panelObject.dispose as () => void)();
        },
        panelObject,
      };
      panels.push(controller);
      return panelObject;
    }),
    createOutputChannel: vi.fn((name: string) => {
      const lines: string[] = [];
      const channel: MockOutputChannel = {
        name,
        lines,
        append: vi.fn((s: string) => {
          lines.push(s);
        }),
        appendLine: vi.fn((s: string) => {
          lines.push(s);
        }),
        replace: vi.fn((s: string) => {
          lines.length = 0;
          lines.push(s);
        }),
        clear: vi.fn(() => {
          lines.length = 0;
        }),
        show: vi.fn(),
        hide: vi.fn(),
        dispose: vi.fn(),
      };
      outputChannels.push(channel);
      return channel;
    }),
    createTextEditorDecorationType: vi.fn(() => ({
      key: "cheeseim-highlight",
      dispose: vi.fn(),
    })),
    showInputBox: vi.fn(),
    showQuickPick: vi.fn(),
    showOpenDialog: vi.fn(),
    showSaveDialog: vi.fn(),
    showInformationMessage: vi.fn(),
    showWarningMessage: vi.fn(),
    showErrorMessage: vi.fn(),
    showTextDocument: vi.fn(async (doc: MockTextDocument, opts?: { selection?: Range }) => {
      const entry = {
        document: doc,
        selection: opts?.selection,
        revealedRanges: [] as Range[],
        decorations: [] as Range[][],
      };
      openedEditors.push(entry);
      return {
        document: doc,
        selection: opts?.selection,
        revealRange: vi.fn((range: Range) => {
          entry.revealedRanges.push(range);
        }),
        setDecorations: vi.fn((_type: unknown, ranges: Range[]) => {
          entry.decorations.push(ranges);
        }),
      };
    }),
  };

  const commands = {
    registerCommand: vi.fn((command: string, handler: (...args: unknown[]) => unknown) => {
      commandHandlers.set(command, handler);
      return new Disposable(() => {
        commandHandlers.delete(command);
      });
    }),
    executeCommand: vi.fn(async (command: string, ...args: unknown[]) => {
      const handler = commandHandlers.get(command);
      if (handler) {
        return handler(...args);
      }
      return undefined;
    }),
  };

  const extensions = {
    getExtension: vi.fn((id: string) => {
      if (id === "vscode.git") {
        if (!gitApi) return undefined;
        return {
          id: "vscode.git",
          isActive: true,
          exports: {
            enabled: true,
            getAPI: () => gitApi,
          },
        };
      }
      return undefined;
    }),
  };

  const env = {
    openExternal: vi.fn(async () => true),
    clipboard: {
      readText: vi.fn(async () => {
        clipboardReadCount += 1;
        return clipboardText;
      }),
      writeText: vi.fn(async (text: string) => {
        clipboardWriteCount += 1;
        clipboardText = text;
      }),
    },
  };

  const vscodeModule = {
    Uri,
    Position,
    Range,
    Selection,
    EventEmitter,
    Disposable,
    ThemeIcon,
    ThemeColor,
    ViewColumn,
    TextEditorRevealType,
    ConfigurationTarget,
    StatusBarAlignment,
    workspace,
    window,
    commands,
    extensions,
    env,
  };

  const createExtensionContext = (
    extensionPath = "/mock/extension",
    globalStoragePath?: string,
  ) => {
    const subscriptions: Array<{ dispose(): unknown }> = [];
    return {
      extensionUri: Uri.file(extensionPath),
      extensionPath,
      globalStorageUri: globalStoragePath ? Uri.file(globalStoragePath) : undefined,
      secrets,
      globalState: createMemento(globalStore, true),
      workspaceState: createMemento(workspaceStore, false),
      subscriptions,
    };
  };

  const resolveWebviewView = (viewId: string): MockWebviewViewController => {
    const provider = webviewViewProviders.get(viewId);
    if (!provider) {
      throw new Error(`No WebviewViewProvider registered for ${viewId}`);
    }
    const base = makeWebviewBase(viewId);
    const visibilityEmitter = new EventEmitter<void>();
    const disposeEmitter = new EventEmitter<void>();
    let visible = true;
    let badge: { value: number; tooltip: string } | undefined;

    const viewObject: Record<string, unknown> = {
      viewType: viewId,
      get visible() {
        return visible;
      },
      get badge() {
        return badge;
      },
      set badge(v: { value: number; tooltip: string } | undefined) {
        badge = v;
      },
      webview: base.webview,
      show: vi.fn(() => {
        visible = true;
        visibilityEmitter.fire();
      }),
      onDidChangeVisibility: visibilityEmitter.event,
      onDidDispose: disposeEmitter.event,
    };

    const controller: MockWebviewViewController = {
      viewType: viewId,
      postedMessages: base.postedMessages,
      webview: base.webview,
      fireMessage: base.fireMessage,
      getPostedByType: base.getPostedByType,
      clearPosted: base.clearPosted,
      get visible() {
        return visible;
      },
      get badge() {
        return badge;
      },
      show: viewObject.show as ReturnType<typeof vi.fn>,
      setVisible: (v: boolean) => {
        visible = v;
        visibilityEmitter.fire();
      },
      dispose: () => {
        disposeEmitter.fire();
        disposeEmitter.dispose();
        visibilityEmitter.dispose();
        base.disposeReceive();
      },
      viewObject,
    };

    resolvedViews.set(viewId, controller);
    provider.resolveWebviewView(viewObject, {}, {});
    return controller;
  };

  const reset = (nextConfig: Record<string, unknown> = {}) => {
    configValues.clear();
    for (const [k, v] of Object.entries(nextConfig)) {
      configValues.set(k, v);
    }
    secretStore.clear();
    globalStore.clear();
    workspaceStore.clear();
    contentProviders.clear();
    webviewViewProviders.clear();
    commandHandlers.clear();
    resolvedViews.clear();
    panels.length = 0;
    openDocs.clear();
    outputChannels.length = 0;
    openedEditors.length = 0;
    gitApi = undefined;
    clipboardText = "";
    clipboardReadCount = 0;
    clipboardWriteCount = 0;
    workspace.isTrusted = true;
    workspace.workspaceFolders = [];
    window.state = { focused: true, active: true };
    window.activeTextEditor = undefined;

    vi.clearAllMocks();
  };

  return {
    vscodeModule,
    createExtensionContext,
    resolveWebviewView,
    getResolvedView: (viewId: string) => resolvedViews.get(viewId),
    getPanels: () => panels,
    getOutputChannels: () => outputChannels,
    getAllOutputText: () => outputChannels.flatMap((c) => c.lines).join("\n"),
    getOpenedEditors: () => openedEditors,
    getSecretStore: () => secretStore,
    getGlobalStore: () => globalStore,
    setKeysForSyncSpy: setKeysForSync,
    setConfig: (fullKey: string, value: unknown) => {
      configValues.set(fullKey, value);
      configEmitter.fire({
        affectsConfiguration: (s: string) =>
          fullKey === s || fullKey.startsWith(`${s}.`) || s.startsWith(`${fullKey}.`),
      });
    },
    setWindowFocused: (focused: boolean) => {
      window.state = { focused, active: focused };
      windowStateEmitter.fire({ focused, active: focused });
    },
    setWorkspaceTrusted: (trusted: boolean) => {
      workspace.isTrusted = trusted;
      if (trusted) {
        trustEmitter.fire();
      }
    },
    setGitApi: (api: MockGitApi | undefined) => {
      gitApi = api;
    },
    setClipboardText: (text: string) => {
      clipboardText = text;
    },
    getClipboardReadCount: () => clipboardReadCount,
    getClipboardWriteCount: () => clipboardWriteCount,
    registerDocument: (doc: MockTextDocument) => {
      openDocs.set(doc.uri.toString(), doc);
    },
    fireTextDocumentChange: (doc: MockTextDocument) => {
      docChangeEmitter.fire({ document: doc });
    },
    fireTextDocumentClose: (doc: MockTextDocument) => {
      docCloseEmitter.fire(doc);
    },
    getContentProvider: (scheme: string) => contentProviders.get(scheme),
    reset,
  };
}
