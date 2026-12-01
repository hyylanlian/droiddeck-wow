# 上游变化时的补丁顺序

上游新增 `Store` 枚举项或 `when (store)` 分支导致编译错误时，按下面顺序补中性分支，并把新锚点加入
`anchors.json`。**不改上游业务逻辑**，只补「这个新商店没有这条 UI/行为」的中性分支。

1. `stores/Store.kt`
   - 新枚举项插在 `BATTLENET(...)` 之后；`folder` 的 `when` 加 `WOWINFINITE -> "WoWForever"`。
2. `ui/StoreChips.kt`
   - `sourceColours`：`Store.WOWINFINITE.id -> SourceColours(...)`。
   - `sourceLabel`：`Store.WOWINFINITE.id -> Store.WOWINFINITE.label`。
3. `ui/StoresPage.kt`
   - `storePalette`：`Store.WOWINFINITE -> accent to deep`。
   - 商店内容 `when`：`st == Store.WOWINFINITE -> WoWInfinitePage(...)`，放在 `else -> Storefront(...)` 前。
4. `ui/ManageStores.kt`
   - `storeAccount`：`store == Store.WOWINFINITE -> StoreAccount.SIGNED_IN`（放在 ITCH 分支前）。
5. `stores/SteamLiveShortcuts.kt`
   - 默认 `include` 排除 `Store.WOWINFINITE.id`（Steam 快捷方式会绕过 `StoreLaunch.prepare`）。
6. `runtime/WowAddons.kt`
   - `targets(game)`：`WOWINFINITE` 返回 `_forever_/Interface/AddOns`。
7. `frontend/WinCompSources.kt` / `frontend/AutoComponents.kt`
   - 对 `WOWINFINITE` 返回空：原生 ARM64 客户端不需要 Windows 运行库组件。
8. `stores/StoreLaunch.kt`
   - `prepare` 首行路由到 `WoWLaunch.prepare`，保证 `WoWLaunch.prepare` 先于游戏启动。
9. `App.kt`
   - `StoresState.register(WoWInfiniteBackend)` + `ensureAccount(this)`；本构建禁用 `UpdateWatch`。
10. `AndroidManifest.xml`
    - `WoWLoginActivity` 声明（在 `StoreLoginActivity` 之后）。

其它上游变化（`StoreBackend` 新方法、`StoreGameSidecar` 新字段、`DownloadQueue` 契约）以编译器为准：
在 `WoWInfiniteBackend` / `WoWInstall.Job` 补实现，锚点文本更新到 `anchors.json`，并重新跑
`integrate.py --check`。
