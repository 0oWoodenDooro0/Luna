# Factory Game — Lua 5.4 基礎語法與沙盒入門

Factory Game 的每台可程式化機器都獨立執行一支 **Lua 5.4** 腳本。以下為純 Lua 基礎語法與本遊戲沙盒規則。

## 1. 變數與型別
```lua
local x = 10            -- 區域變數（建議永遠加 local）
local name = "iron"     -- 字串
local flag = true       -- 布林值（只有 false 與 nil 為假，0 是真！）
local empty = nil       -- 空值
```

## 2. 條件判斷與迴圈
```lua
if level < 18 then
  mode = "low"
elseif level < 30 then
  mode = "mid"
else
  mode = "high"
end

while true do
  -- 機器主迴圈：系統會自動在每個 tick（5 秒）推進，不需手動排程
end
```
- 不等於寫作 `~=`（不是 `!=`）；邏輯運算子為 `and`、`or`、`not`。

## 3. Table（陣列與字典）
```lua
local pos = { x = 35, y = 25 }   -- 字典：pos.x == 35
local list = { "iron", "coal" }  -- 陣列：索引從 1 開始（list[1] == "iron"，#list == 2）

for i, item in ipairs(list) do
  -- 依序走訪陣列元素
end
```

## 4. 函式
```lua
local function add(a, b)
  return a + b
end
```

## 5. Factory Game 沙盒規則
- **可用標準庫**：`math`、`string`、`table` 與基礎純函式（`pairs`、`ipairs`、`tonumber`、`tostring`、`type`、`pcall`、`assert` 等）。
- **停用模組**：`io`、`os`、`debug`、`package`、`require`、`load`、`coroutine`。
- **無顯式排程**：不提供 `yield`、`wait`、`step` 或阻塞式移動原語；系統每 `5 秒`（1 tick）自動推進，耗時硬體動作會透明等待完成。
- **機器隔離與 `getComponent(id)`**：每台機器僅能直接存取自身套件（`rover`、`solar`、`station`）。跨機器或基地設施（`"rover"`、`"station"`、`"solar-panel-<n>"`、`"grid"`、`"base"`、`"market"`）須透過全域 `getComponent(id)` 取得唯讀代理（僅含查詢函式，不含控制與寫入函式；未知 ID 回傳 `nil`）。
- **動作 `status` 契約**：所有硬體動作皆可直接呼叫（無前置檢查函式），統一回傳 `{ status = "ok" | "<code_name>", ... }`；成功時 `status` 為 `"ok"`，條件不符時回傳對應的 snake_case 狀態碼。
- **查詢各套件 API**：使用 `/factory docs package:<名稱>`（支援 `rover`、`solar`、`grid`、`station`、`base`、`market`）。
