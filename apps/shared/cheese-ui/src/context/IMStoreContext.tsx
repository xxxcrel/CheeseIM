import { createContext, useContext, type ReactNode } from "react";
import { useStore, type StoreApi } from "zustand";
import type { IMPlatformConfig, IMUIStore } from "../types/im";

interface IMStoreContextValue {
  store: StoreApi<IMUIStore>;
  platform: IMPlatformConfig;
}

const IMStoreContext = createContext<IMStoreContextValue | null>(null);

export interface IMStoreProviderProps<S extends IMUIStore> {
  store: StoreApi<S>;
  platform: IMPlatformConfig;
  children: ReactNode;
}

/**
 * 向共享 UI 组件树注入当前宿主（Web 或全平台桌面端）的 Zustand Store 与平台能力配置。
 */
export function IMStoreProvider<S extends IMUIStore>({
  store,
  platform,
  children,
}: IMStoreProviderProps<S>) {
  return (
    <IMStoreContext.Provider
      value={{
        store: store as unknown as StoreApi<IMUIStore>,
        platform,
      }}
    >
      {children}
    </IMStoreContext.Provider>
  );
}

export function useIMStore<T>(selector: (state: IMUIStore) => T): T {
  const ctx = useContext(IMStoreContext);
  if (!ctx) {
    throw new Error("useIMStore 必须在 IMStoreProvider 内部使用");
  }
  return useStore(ctx.store, selector);
}

export function useIMStoreApi(): StoreApi<IMUIStore> {
  const ctx = useContext(IMStoreContext);
  if (!ctx) {
    throw new Error("useIMStoreApi 必须在 IMStoreProvider 内部使用");
  }
  return ctx.store;
}

export function useOptionalIMStoreApi(): StoreApi<IMUIStore> | null {
  const ctx = useContext(IMStoreContext);
  return ctx ? ctx.store : null;
}

export function useIMPlatform(): IMPlatformConfig {
  const ctx = useContext(IMStoreContext);
  if (!ctx) {
    throw new Error("useIMPlatform 必须在 IMStoreProvider 内部使用");
  }
  return ctx.platform;
}
