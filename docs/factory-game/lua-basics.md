# Factory Game — Lua 5.4 基礎語法與沙盒入門

Factory Game 的每台可程式化機器都獨立執行一支 **Lua 5.4** 腳本。以下是最常用的語法與本遊戲的沙盒規則。

## 1. 變數與型別
```lua
local x = 10            -- 區域變數（建議永遠加 local）
local name = "iron"     -- 字串
local ok = true         -- 布林值（只有 false 與 nil 為假，0 是真！）
local empty = nil       -- 空值
```

## 2. 條件判斷與迴圈
```lua
if bat < 18 then
  rover.nav.setThrottle(0.35)
elseif bat < 30 then
  rover.nav.setThrottle(0.6)
else
  rover.nav.setThrottle(1.0)
end

while true do
  -- 機器主迴圈：引擎會自動在每個 tick（5 秒）推進，不需手動 yield/wait
end
```
- 不等於寫作 `~=`（不是 `!=`）；邏輯運算子為 `and`、`or`、`not`。

## 3. Table（陣列與字典）
```lua
local pos = { x = 35, y = 25 }   -- 字典：pos.x == 35
local list = { "iron", "coal" }  -- 陣列：索引從 1 開始（list[1] == "iron"，#list == 2）

for i, vein in ipairs(rover.scanner.getKnownVeins()) do
  if vein.scanned then
    -- 讀取已掃描礦脈
  end
end
```

## 4. 函式
```lua
local function isNearBase()
  return rover.nav.distanceTo(0, 0) <= 5
end
```

## 5. Factory Game 沙盒規則
- **可用標準庫**：`math`、`string`、`table` 與基礎純函式（`pairs`、`ipairs`、`tonumber`、`tostring`、`type`、`pcall`、`assert` 等）。
- **停用模組**：`io`、`os`、`debug`、`package`、`require`、`load`、`coroutine`。
- **無顯式排程**：不提供 `yield`、`wait`、`step` 或阻塞式 `moveTo`；系統每 `5 秒`（1 tick）自動推進，耗時硬體動作會透明等待完成。
- **查詢各套件 API**：使用 `/factory docs package:<名稱>`（支援 `rover`、`solar`、`grid`、`station`、`base`、`market`）。
