# 完美校园 · 智慧用水（饮用水）蓝牙洗浴（蓝牙水控）接口文档

本文档说明「智慧用水」H5（`vwater.59wanmei.com`）里**蓝牙洗浴 / 蓝牙水控**的完整流程与接口：手机通过低功耗蓝牙（BLE）直接连接水控终端，云端只负责**生成待写入终端的加密帧**、**解析终端返回帧**、**下单**和**上传消费记录**。

> 与 `热水使用接口说明.md` 的区别：
> - **在线热水**（`zfbtermcodeopenvalve` 等）：云端直接控设备，手机只调 HTTP；
> - **蓝牙洗浴**（本文档）：设备离线，手机必须先通过 BLE 连上终端，再把云端给的帧写进去、把终端通知读回来交给云端解析。
>
> 两个流程共用的底座（`entrance`、`JSESSIONID`、`outid`、`uuid`、`encrypt` 头）见 `完美校园接口说明.md` 第 5 节。

---

## 1. 涉及的两个 HTTP 接口

### 1.1 业务接口 `WXInvokFront`（同在线热水）

```http
POST https://vwater.59wanmei.com/usewater/api/use/water/h5/WXInvokFront/
```

请求头 `encrypt` / `timestamp` / `uuid` + `Cookie: JSESSIONID`，表单 `param=<JSON>&source=wx`。蓝牙流程里用到的业务命令：

| cmd | 作用 |
|---|---|
| `getWaterParam` | 取平台默认蓝牙限额（`water_maxopfare`、`water_maxtime`） |
| `GetWaterTermList` | 取当前账号已绑定的蓝牙水控终端列表 |
| `EditWaterTerm` | 绑定 / 改备注 / 删除已绑定终端 |
| `WaterPayRequest` | 蓝牙开阀**下单**，拿 `totermdata` 和余额 `oddfare` |
| `WaterPayCommit` | 上传终端产生的**消费记录**（`bluetooth_data`） |
| `uploadAlertMsg` | 上传用水异常信息 |

### 1.2 蓝牙帧编解码接口 `blueInvokFront`

```http
POST https://vwater.59wanmei.com/usewater/api/use/water/h5/blueInvokFront
Content-Type: application/x-www-form-urlencoded;charset=UTF-8
Cookie: JSESSIONID=...
```

表单只有两个字段（**不需要** `encrypt` / `timestamp` / `uuid` 头）：

```text
method=<命令名>&param=<JSON字符串>
```

其中 `param` 是紧凑 JSON：`{"cmd":"<命令名>", ...参数}`，`method` 与 `param.cmd` 相同。

响应**直接**是 JSON（没有 `body` 再包一层），成功时形如 `{"result":"<16进制帧>", ...附加字段}`。

它负责两件事：
- **出帧**：手机要写给终端的命令帧（`GetKey`、`GetLog`、`GetOrderno`、`GetControlStatus`、`EndConsumption`、`recordUploadResult`、`keepConnecting`）；
- **解帧**：终端通过 BLE 通知上来的数据，整帧 16 进制交给 `GetNotiResult`，云端解密并解析成 JSON 对象返回。

---

## 2. BLE 层约定

| 项 | 值 |
|---|---|
| 蓝牙桥接 | App 内置 JSAPI `WmxyBluetooth`（`window.wanxiao_bluetooth.executeBindMethod(...)`），文件 `wmxy-js-bluetooth-api-v2.0.0.js` |
| 设备广播名 | `BT<6位终端码>` 或 `BT-water(<6位终端码>)`，例如 `BT123456`、`BT-water(123456)` |
| 扫描参数 | `allowDuplicatesKey:false`、`interval:0`、`timeout:10000`（10 秒） |
| Service UUID | `0000FF12-0000-1000-8000-00805F9B34FB`（短 UUID `FF12`） |
| 写特征 UUID | `0000FF01-0000-1000-8000-00805F9B34FB`（短 `FF01`） |
| 通知特征 UUID | `0000FF02-0000-1000-8000-00805F9B34FB`（短 `FF02`） |
| 写数据 | 16 进制字符串（云端 `result` 字段原样写入） |
| 读数据 | 打开 `notify` 订阅 `FF02`，把通知拼成完整帧 |

**长帧分包写入**（H5 里的规则）：帧 16 进制长度 ≤ 40 个字符时一次写入；超过 40 时按每 32 个字符（16 字节）切块，每块前面加 4 字节头再以 100ms 间隔依次写入：

```text
分包值 = "ff" + 整帧[14:16] + (总包数16进制 + 当前包序号16进制) + 本包长度16进制(2位) + 本包数据
```

**通知组包**：一帧以 `aa` 开头，第 2 个字节（`byte[1]`）是整帧长度，收齐后把整帧转成 16 进制字符串（小写）作为 `data` 调 `GetNotiResult`。

> 用自研 App 实现时，用系统 BLE API 按上表的 Service / 特征 UUID 连接即可，不需要 App 的 `WmxyBluetooth` 桥。

---

## 3. 命令总览

### 3.1 `blueInvokFront`（出帧 / 解帧）

| method | 作用 | 关键参数 | 返回 |
|---|---|---|---|
| `GetKey` | 取**认证帧**并拿 `R1` | `customer_code`、`customerid` | `result`(帧)、`R1` |
| `GetLog` | 取**查记录帧** | `poscode`、`R1`、`R2` | `result`(帧) |
| `GetNotiResult` | 解析终端通知 | `data`(整帧 hex)、`R1`、`R2` | 解析结果对象（含 `type`） |
| `keepConnecting` | 取**保活帧** | `poscode`、`R1`、`R2` | `result`(帧) |
| `GetOrderno` | 取**下单/开阀帧** | `poscode`、`limitTime`、`limitMoney`、`orderData`、`R1`、`R2` | `result`(帧) |
| `GetControlStatus` | 取**查状态帧** | `poscode`、`R1`、`R2` | `result`(帧) |
| `EndConsumption` | 取**结束消费帧** | `poscode`、`R1`、`R2` | `result`(帧) |
| `recordUploadResult` | 取**记录回执帧** | `poscode`、`uploadResult`、`R1`、`R2` | `result`(帧) |

> `R1`、`R2` 是密钥交换得到的两个密钥材料，`GetKey` 拿 `R1`，终端应答里带回 `R2`；之后的每个命令都要把 `R1`、`R2` 原样带上，云端靠它们加密/校验帧。

### 3.2 `WXInvokFront`（业务）

| cmd | 作用 | 关键参数 | 关键返回 |
|---|---|---|---|
| `getWaterParam` | 默认蓝牙限额 | 无 | `water_maxopfare`(分)、`water_maxtime`(分钟)、`retcode:100` |
| `GetWaterTermList` | 已绑定终端列表 | `customerid`、`timestamp` | `count`、`rec[]`（`TERMNAME`/`POSCODE`/`MEMO`/`ID`） |
| `EditWaterTerm` | 绑定/改名/删除 | `optype`(0 绑定 /1 改名 /2 删除)、`poscode`、`customerid`、`outid`、`memo`、`id`、`timestamp` | `retcode`（100 成功，200 已存在）、`retmsg` |
| `WaterPayRequest` | 下单 | `order_mode`、`customerid`、`acccode:216`、`scene_info`、`out_trade_no`、`opdt`、`poscode`、`randomnum` | `retcode:100`、`totermdata`、`oddfare`(分) |
| `WaterPayCommit` | 上传消费记录 | `bluetooth_data` | `retcode`（100 或 300 视为成功） |
| `uploadAlertMsg` | 上传异常 | `poscode`、`customerid`、`typeid`、`opdt`、`title`、`alertmsg` | — |

---

## 4. 首次绑定终端（添加设备）

```text
用户输入设备显示的 6 位终端码 TERMNAME
   │
   ├─ BLE 扫描（名字含 BT<TERMNAME> 或 BT-water(<TERMNAME>)）→ 停止扫描 → 连接
   │
   ├─ 订阅 notify（FF02）
   │
   ├─ GetKey（customer_code、customerid）→ 写 result 帧
   │      └─ 终端通知 → GetNotiResult → type=1
   │            → 成功: resultcode=0，保存 R2、authenticationRandom、poscode、status、customerid
   │            → 失败: 提示「权限认证未通过」
   │
   ├─ GetLog（poscode、R1、R2）→ 写 result 帧
   │      └─ 终端通知 → GetNotiResult → type=2
   │            ├─ resultcode=1（终端有离线记录）：
   │            │     WaterPayCommit(bluetooth_data=record)   ← 上传消费记录
   │            │     成功(retcode 100/300) → recordUploadResult(uploadResult=0) → 写帧 → 通知 type=6 → 继续
   │            └─ resultcode=0（无记录）：直接继续
   │
   └─ EditWaterTerm(optype=0, poscode=parseInt(poscode,16), memo:"", id:0)
          └─ retcode=100 → 绑定成功
             retcode=200 → 该设备已存在
```

- 首次绑定页提示语是「请输入设备显示区域的六位数字」。
- 绑定成功后设备记录在平台，下次进入「蓝牙」页直接列在「当前设备」里，不用再输码。

---

## 5. 已绑定设备：一次完整洗浴流程

### 5.0 进入蓝牙页

- `getWaterParam` → 平台默认限额：抓包实测返回

```json
{"result":200,"message":"获取成功","body":{"water_maxopfare":1000,"water_maxtime":60,"retmsg":"获取成功","retcode":100}}
```

  即默认单次最大金额 `1000` 分（¥10.00）、最大时长 `60` 分钟。
- 本地限额：H5 把用户在设置页改过的限额存在 `localStorage` 键 `ble-max-limit<customerCode><customerid>`，内容 `{"max_fare_limit":<分>,"max_time_limit":<分钟>}`；没有本地值时才用上面的平台默认值。蓝牙限额是**存在手机本地**，不像在线热水调 `zfbsavelimit` 存服务端。
- `GetWaterTermList(customerid, timestamp)` → `{count, rec:[{TERMNAME, POSCODE, MEMO, ID, ...}]}`，空列表则进「添加设备」。

### 5.1 点设备 → 连接 + 密钥交换 + 查离线记录

与第 4 步相同：BLE 连接 → notify → `GetKey` → `GetNotiResult(type=1)` → 得 `R1/R2/poscode/randomnum/status/customerid`；再 `GetLog` → `GetNotiResult(type=2)`；如有离线记录先 `WaterPayCommit` + `recordUploadResult`（同 4）。

全部完成后本地保存 `{deviceInfo, device, keys:{R1,R2}, poscode, randomnum}`，进入「蓝牙洗浴」控制页。

### 5.2 判断终端状态（决定进入哪个界面）

`GetKey` 应答里 `status` 和 `customerid`（16 进制字符串）：

| 条件 | 含义 | H5 行为 |
|---|---|---|
| `status == 0` | 空闲 | 进入控制页显示「空闲中」，发 `keepConnecting` 保活（每 **4 秒**一次），等用户点「开始使用」 |
| `status == 1` 且 `customerid` 等于当前用户 | 自己上次没断开、还在用水 | 进入控制页直接显示「使用中」，认为 `isContinue=true`，只拉 `GetControlStatus` 刷新当前金额/时长 |
| `status == 1` 且 `customerid` 不是当前用户 | 他人使用中 | 提示「水控器当前正在使用中」，断开 |

### 5.3 开始使用（下单 → 开阀）

#### ① `WaterPayRequest`（HTTP，向平台下单）

```json
{
  "cmd": "WaterPayRequest",
  "ver": "2.0", "source": "wx",
  "order_mode": "bluetoothwater",
  "customerid": "<customerid>",
  "acccode": 216,
  "scene_info": "蓝牙水控ant_mini",
  "out_trade_no": "<yyyyMMddHHmmss + 毫秒 + poscode + 6位随机数>",
  "opdt": "2026-12-21 21:10:00",
  "poscode": 18,
  "randomnum": 12345678
}
```

| 字段 | 说明 |
|---|---|
| `poscode` | `parseInt(poscode, 16)`，即 16 进制字符串转十进制整数 |
| `randomnum` | `parseInt(authenticationRandom, 16)`，同样按 16 进制转整数 |
| `opdt` | 当前时间 `YYYY-MM-DD HH:mm:ss` |
| `out_trade_no` | 当前时间串（年月日时分秒 + 毫秒）+ `poscode` 原字符串 + 6 位随机数字 |

成功响应（`retcode == 100`）：

```json
{"retcode":100, "totermdata":"<给终端用的下单数据串>", "oddfare":394, ...}
```

`oddfare` 单位是**分**（394 = ¥3.94）。失败时提示 `retmsg`。

#### ② 余额校验（前端逻辑）

先确定本次限额 `{time, opfare}`：

- 本地/平台限额为空时：`{time: water_maxtime(60), opfare: water_maxopfare(1000)}`
- 否则：`{time: max_time_limit(分钟), opfare: max_fare_limit(分)}`

然后：

- 预留代扣用户（`bluetooth_withhold=="true"` 且 `bluetooth_paycode=="9999"`）→ 跳过余额校验直接下一步；
- `oddfare <= 0` → 弹窗「您当前卡余额 X 元，请充值后使用」，不继续；
- `oddfare < opfare` → 弹窗「余额低于单次最大消费限额，是否继续使用？」，确认后继续；
- 否则继续。

#### ③ `GetOrderno`（blueInvokFront）→ 写入终端开阀

```json
{
  "cmd": "GetOrderno",
  "poscode": "<poscode 原值>",
  "limitTime": "<time 的 4 位16进制>",
  "limitMoney": "<opfare 的 4 位16进制>",
  "orderData": "<totermdata>",
  "R1": "<R1>", "R2": "<R2>"
}
```

- `limitTime = hex(time).zfill(4)`，`time` 单位**分钟**（例如 60 → `"003c"`）
- `limitMoney = hex(opfare).zfill(4)`，`opfare` 单位**分**（例如 1000 → `"03e8"`）
- `orderData` 就是上一步返回的 `totermdata` 字符串

返回 `{"result":"<帧>"}` → 通过 BLE 写入 `FF01` → 终端通知 → `GetNotiResult` → `type=3`：

| 字段 | 含义 |
|---|---|
| `resultcode` | `0` 开阀成功；其他失败（提示「开阀失败，请稍后重试」） |

`resultcode == 0` 时 H5 提示「开阀成功」，开始计费显示并启动轮询。

### 5.4 使用中：每 717ms 查询一次水控状态

```json
{"cmd":"GetControlStatus","poscode":"<poscode>","R1":"<R1>","R2":"<R2>"}
```

返回 `{"result":"<帧>"}` → BLE 写入 → 终端通知 → `GetNotiResult` → `type=4`：

| 字段 | 含义 | 单位/示例 |
|---|---|---|
| `resultcode` | `0` 成功 | |
| `consumptionAmount` | 当前消费金额 | 分（前端 `/100` 显示元） |
| `consumptionTime` | 计费起点（Unix 秒） | 前端用 `当前时间 - consumptionTime` 还原已用时长 |
| `waterControlStatus` | `0` 正常；非 0 异常 | |
| `waterControlStatusDesc` | 异常描述 | 直接 toast 给用户 |
| `opdt` | 平台时间字符串 | 异常上报时用 |

处理逻辑：

- `waterControlStatus != 0`：**异常**。停止轮询与计时 → toast `waterControlStatusDesc` → 调 HTTP `uploadAlertMsg` 上报 → 自动执行结束流程（`EndConsumption`）。
- `isContinue == true`（继续上次用水）：用 `now - consumptionTime` 作为已用时长，继续计时与轮询。

**超时保护**：页面启动一个 5 秒定时器，期间只要收到任意通知就把 `isTimeOut` 复位为 false；若连续约 5 秒没有任何蓝牙应答，则判定超时，主动断开 BLE 并退出页面。

### 5.5 结束用水（关阀 → 上传消费记录）

用户点「结束使用」：

1. 停掉 `GetControlStatus` 轮询和计时定时器；
2. 提示「正在关阀,请稍后...」，等待 **600ms**；
3. `blueInvokFront` 调 `EndConsumption`：

```json
{"cmd":"EndConsumption","poscode":"<poscode>","R1":"<R1>","R2":"<R2>"}
```

4. 返回 `result` 帧 → BLE 写入 → 终端通知 → `GetNotiResult` → `type=5`：

| 字段 | 含义 |
|---|---|
| `resultcode` | `1` 终端产生了消费记录；其他表示无记录 |
| `amount` | 本次消费金额，单位分（前端 `/100`） |
| `time` | 结束时间（Unix 秒），前端用 `now - time` 算本次时长 |
| `record` | 消费记录数据（`resultcode=1` 时用于上传平台） |

5. 若 `resultcode == 1`，调 HTTP `WaterPayCommit` 上传记录：

```json
{"cmd":"WaterPayCommit","ver":"2.0","source":"wx","bluetooth_data":"<record>"}
```

   返回 `retcode == 100` 或 `300` 视为上传成功；否则断开并提示「服务器出现错误，请稍后重试」。

6. 成功后调 `blueInvokFront` 的 `recordUploadResult` 通知终端“记录已收”：

```json
{"cmd":"recordUploadResult","poscode":"<poscode>","uploadResult":0,"R1":"<R1>","R2":"<R2>"}
```

   → 写 `result` 帧 → 终端通知 → `GetNotiResult` → `type=6` → 断开 BLE，流程结束（H5 页面 5 秒倒计时后返回）。

7. 若 `resultcode != 1`（无记录）：直接断开 BLE。

### 5.6 异常上报 `uploadAlertMsg`（HTTP）

```json
{
  "cmd": "uploadAlertMsg",
  "ver": "2.0", "source": "wx",
  "poscode": 18,
  "customerid": "<customerid>",
  "typeid": 3,
  "opdt": "<异常应答里的 opdt>",
  "title": "蓝牙水控上传异常",
  "alertmsg": "<waterControlStatusDesc>"
}
```

- `poscode` 同样用 `parseInt(poscode, 16)`；`typeid` 即 `waterControlStatus`。

---

## 6. `GetNotiResult` 的返回结构

`blueInvokFront` 入参 `{"cmd":"GetNotiResult","data":"<整帧16进制>","R1":"<R1>","R2":"<R2>"}`，返回对象里的 `type` 表示这是哪条命令的应答：

| `type` | 应答来源 | 主要字段 |
|---|---|---|
| 1 | `GetKey`（8001 交换密钥） | `resultcode`、`R2`、`authenticationRandom`、`poscode`、`status`、`customerid`（hex） |
| 2 | `GetLog`（8002 查记录） | `resultcode`（1 有记录 / 0 无）、`record` |
| 3 | `GetOrderno`（8003 下单开阀） | `resultcode` |
| 4 | `GetControlStatus`（8004 查状态） | `resultcode`、`consumptionAmount`(分)、`consumptionTime`、`waterControlStatus`、`waterControlStatusDesc`、`opdt` |
| 5 | `EndConsumption`（8005 结束） | `resultcode`、`amount`(分)、`time`、`record` |
| 6 | `recordUploadResult`（8006 记录回执） | `resultcode` |

---

## 7. 完整时序（文本图）

```text
[进入蓝牙页]
  HTTP  getWaterParam ──────────────► 默认限额 (water_maxopfare 分, water_maxtime 分钟)
  HTTP  GetWaterTermList ───────────► 已绑定终端列表
  [点设备 / 输入6位码绑定]
  BLE   scan BT<码> / BT-water(<码>) → connect → notify(FF02)
  ── 密钥交换 ──────────────────────────────────────────────
  BLUE  GetKey ──► 写帧 ──► 通知 ──► GetNotiResult(type1) ──► R1,R2,poscode,randomnum,status,customerid
  BLUE  GetLog  ──► 写帧 ──► 通知 ──► GetNotiResult(type2) ──► (有记录?) WaterPayCommit + recordUploadResult
  (未绑定) HTTP EditWaterTerm(optype=0) ──► 绑定成功
  ── 使用 ──────────────────────────────────────────────────
  [空闲] BLUE keepConnecting 每 4s
  [点击开始] HTTP WaterPayRequest ──► totermdata, oddfare
  BLUE  GetOrderno ──► 写帧 ──► 通知 ──► GetNotiResult(type3) ──► 开阀成功
  [使用中] 每 717ms: BLUE GetControlStatus ──► 写帧 ──► 通知 ──► GetNotiResult(type4) ──► 金额/时长
  [异常] HTTP uploadAlertMsg → 自动结束
  [点击结束] BLUE EndConsumption ──► 写帧 ──► 通知 ──► GetNotiResult(type5) ──► amount,time,record
        ├─ 有记录: HTTP WaterPayCommit(bluetooth_data=record) ──► BLUE recordUploadResult ──► type6 ──► 断开
        └─ 无记录: 断开
```

---

## 8. 错误与边界情况

| 现象 | 原因 / 处理 |
|---|---|
| `GetKey` 应答 `resultcode != 0` | 权限认证未通过，提示「权限认证未通过，请稍后重试」 |
| `GetLog` / `recordUploadResult` 拿不到 `result` 帧 | 云端出帧失败，提示「服务器出现错误，请稍后重试」 |
| `WaterPayRequest` `retcode != 100` | 下单失败，提示 `retmsg`（默认「下单失败，请重试」） |
| `oddfare <= 0` | 卡余额为 0，提示充值后使用 |
| `oddfare < 本次限额` | 弹确认框，用户确认后仍可开阀 |
| `GetOrderno` 应答 `resultcode != 0` | 开阀失败，提示「开阀失败，请稍后重试」 |
| 使用中 `waterControlStatus != 0` | 异常停水：toast `waterControlStatusDesc`，`uploadAlertMsg` 上报，自动走结束流程 |
| `WaterPayCommit` `retcode` 非 100 / 300 | 消费记录上传失败，断开并提示「服务器出现错误，请稍后重试」 |
| 连续约 5 秒没有收到蓝牙通知 | BLE 超时，主动断开退出 |
| 扫描 10 秒超时 / 设备名不存在 | 提示扫描超时或设备未找到；确认设备名是 `BT<6位码>` 或 `BT-water(<6位码>)` |
| 连接后 `uuid` 不在白名单 | 前端日志「uuid未在白名单列表」，不订阅通知 |
| 终端状态 `status==1` 且不是自己 | 提示「水控器当前正在使用中」 |
| 绑定 `EditWaterTerm` 返回 `retcode:200` | 「该设备已存在」，直接可用 |
| 写帧长度 > 40 hex | 按 32 hex 分包、每包加 4 字节头、间隔 100ms 写入 |

---

## 9. 数据来源与验证状态

- **流程、命令、参数、判定逻辑、UUID、提示文案**：全部来自智慧用水 H5 前端脚本 `ncp_unpack/h5_apps/water__app.89ec9fbfe4bf5925b116.js`（页面组件 `bluetooth` / `addDevice` / `deviceConnect`）、`water__wmxy-js-bluetooth-api-v2.0.0.js`（BLE 桥接 JSAPI）及 `water__wanxiao-js-api-v1.3.9.js`。
- **已实测（抓包中真实 App 返回）**：`getWaterParam` → `{"result":200,...,"water_maxopfare":1000,"water_maxtime":60,"retcode":100}`；`zfbgetcustoddfare` → `oddfare="3.94"`。
- **未在线验证**：`blueInvokFront` 全系列（`GetKey`/`GetLog`/`GetNotiResult`/`GetOrderno`/`GetControlStatus`/`EndConsumption`/`recordUploadResult`/`keepConnecting`）、`WaterPayRequest`、`WaterPayCommit`、`uploadAlertMsg`、`EditWaterTerm`、`GetWaterTermList` 均需真实 BLE 终端配合，本文按前端代码整理，**未实际发起过请求**；接入时请先在真机 + 真实终端上跑通绑定与一次小额用水全流程。
- **一个关键限制**：蓝牙流程依赖手机 BLE 直连终端，纯服务端脚本无法代替（必须由手机/带蓝牙的客户端完成 BLE 读写）；云端 `blueInvokFront` 只做帧编解码和业务记账。
