# 完美校园 · 智慧用水（饮用水）热水使用接口文档

本文档说明「智慧用水」H5（`vwater.59wanmei.com`）里**使用热水**的完整接口流程：输入设备上的 **6 位终端码**开阀 → 轮询用水状态 → 关阀结束。

> 与 `完美校园接口说明.md` 第 5 节的关系：第 5 节讲的是入口鉴权、`WXInvokFront` 公共协议和用水记录查询；本文档专讲 `zfb*` 系列的热水使用命令，协议底座直接复用（见第 2 节）。

---

## 1. 它是什么

在完美校园 App 首页的「智慧用水」里，热水/开水设备的使用方式：

1. 在设备上扫码或直接看设备上显示的 **6 位数字**（终端码 `termcode`）；
2. App 输入这 6 位数字，携带「卡余额」和「单次限时限额」调用开阀接口；
3. 设备出水，App 每 5 秒轮询一次阀门/用水状态；
4. 点「结束用水」调用关阀接口；
5. 用水扣费记录稍后出现在消费明细里（`getwaterconsume` 可查）。

限额类型（`limittype`）一共四种，热水是 `2`：

| limittype | 场景 |
|---|---|
| 1 | 公共浴室 |
| **2** | **热水（本文档）** |
| 3 | 宿舍淋浴 |

---

## 2. 前置条件（协议底座）

所有命令都发往同一个接口：

```http
POST https://vwater.59wanmei.com/usewater/api/use/water/h5/WXInvokFront/
Content-Type: application/x-www-form-urlencoded;charset=UTF-8
```

### 2.1 先用校园会话换 H5 票据

```http
GET https://vwater.59wanmei.com/usewater/api/use-water/entrance
    ?source=wx&tVer=20260918&versionnum=1050837101
    &customerId=<customerid>&systemType=Android&UAinfo=wanxiao
    &versioncode=10589101&token=<校园 session>
User-Agent: <H5 UA>
```

- 跟随 302 落到 `xqh5.17wanxiao.com/water3to1/index.html?...`
- 保存 Cookie `JSESSIONID`
- 从最终 URL query 取 `outid`（学号）、`source`（通常 `wx`）、`uuid`
- H5 UA 示例：`Mozilla/5.0 (Linux; Android 12; SM-S9280 Build/V417IR; wv) AppleWebKit/537.36 (KHTML, like Gecko) Version/4.0 Chrome/110.0.5481.154 Mobile Safari/537.36 Wanxiao/5.8.9 Wmxy/5.8.37`

### 2.2 每个请求的公共头与 body

| 位置 | 字段 | 说明 |
|---|---|---|
| Header | `encrypt` | `base64(AES-128-ECB/PKCS7(key="wanmeixiaoyuan11", 明文="<uuid>-<13位毫秒时间戳>"))` |
| Header | `timestamp` | 13 位毫秒时间戳，必须与 encrypt 明文里的一致 |
| Header | `uuid` | 2.1 拿到的 uuid |
| Header | `Cookie` | `JSESSIONID=...` |
| Body | `param` | 紧凑 JSON 字符串，`{"cmd":"...","ver":"2.0","source":"<source>","outid":"<outid>", ...}` |
| Body | `source` | 通常 `wx` |

建议附带头：`Origin: https://xqh5.17wanxiao.com`、`Referer: https://xqh5.17wanxiao.com/`、`x-requested-with: com.newcapec.mobile.ncp`、`systemtype: Android`、`uainfo: wanxiao`、`versioncode: 10589101`、`versionnum: 1050837101`。

响应为 JSON，业务结果可能在字符串化的 `body` 里，需再 `json.loads` 一次。

### 2.3 时间戳格式（重要坑）

- **请求头 `timestamp`**：13 位毫秒时间戳。
- **`param.timestamp`**：**14 位 `YYYYMMDDHHMMSS`**，例如 `20261220030130`。
  - `zfb*` 系列命令**必须**用 14 位；用 12 位 `yyMMddHHmmss` 会直接返回 `{"code":500,"msg":"运行时异常:null"}`（之前踩过这个坑）。
  - 生成方法：`time.strftime("%Y%m%d%H%M%S")`。

---

## 3. 命令总览

| cmd | 作用 | 关键入参 | 关键返回 |
|---|---|---|---|
| `zfbgetcustoddfare` | 查卡余额 | — | `oddfare` |
| `zfbquerylimit` | 查限额设置 | `limittype` | `max_fare_limit`、`max_time_limit`、`watermaxfare`、`watermaxtime` |
| `zfbsavelimit` | 保存限额 | `limittype`、`max_fare_limit`、`max_time_limit` | `result` |
| `zfbtermcodeopenvalve` | **输 6 位终端码开阀** | `termcode`、`max_fare_limit`、`max_time_limit`、`scene:1` | `termid`、`recno`、`opresult`、`opmsg`、`start_opdt`、`current_opdt` |
| `zfbscanopenvalve` | 扫码开阀 | `qrcontent`、`max_fare_limit`、`max_time_limit`、`scene:1` | 同上 |
| `zfbgetcontroltermbyrecno` | **轮询阀门/用水状态** | `termid`、`recno`、`limittype:2` | `opresult`、`opmsg`、`term_status`、`end_type`、`start_opdt`、`current_opdt` |
| `zfbtermcodeclosevalve` | **关阀（结束用水）** | `termid`、`recno` | `opresult`、`opmsg`、`term_status` 等 |
| `getposworktype` | 特殊工作方式（仅保留/合约用户 paycode=9999 时用） | `poscode`（即终端码） | `worktype` |

---

## 4. 一步步调用

以下 `ts14` 均指 `YYYYMMDDHHMMSS`。

### 4.1 查余额 `zfbgetcustoddfare`

```json
{"cmd":"zfbgetcustoddfare","outid":"<outid>","timestamp":"<ts14>","ver":"2.0","source":"wx"}
```

实测抓包返回（解析 `body` 后）：

```json
{"result":"0","oddfare":"3.94","message":"账户余额查询成功"}
```

- `result` 为 `"0"` 成功；`oddfare` 单位为元，和校园卡主余额一致。

### 4.2 查热水限额 `zfbquerylimit`

```json
{"cmd":"zfbquerylimit","outid":"<outid>","limittype":2,"timestamp":"<ts14>","ver":"2.0","source":"wx"}
```

实测抓包返回（limittype=2 热水）：

```json
{"result":"0","data":{
  "max_fare_limit":1000,"max_time_limit":10,
  "watermaxfare":10,"watermaxtime":10,
  "limittype":2,
  "showermaxfare":0,"showermaxtime":0,
  "dormshowermaxfare":0,"dormshowermaxtime":0,
  "bluemaxtime":0,"bluemaxfare":0
},"message":"参数查询成功"}
```

字段和单位：

| 字段 | 含义 | 单位 | 实测（limittype=2） |
|---|---|---|---|
| `max_fare_limit` | 单次最大消费金额 | **分** | 1000（= ¥10.00） |
| `max_time_limit` | 单次最大时长 | **分钟** | 10 |
| `watermaxfare` | 热水单次最大金额（展示用） | 元 | 10 |
| `watermaxtime` | 热水单次最大时长（展示用） | 分钟 | 10 |

> 前端展示值 = `100 * watermaxfare`（分），所以 `watermaxfare` 是元；而 `max_fare_limit` 已经是分。开阀时直接传 `max_fare_limit` / `max_time_limit` 原值。

如果 `max_fare_limit` 或 `max_time_limit` 为 0 / 不存在，说明没有设置限额，需先设置（`zfbsavelimit`）再开阀。

### 4.3 开阀 `zfbtermcodeopenvalve`（核心）

```json
{"cmd":"zfbtermcodeopenvalve","outid":"<outid>","termcode":"123456",
 "paycode":null,"max_fare_limit":1000,"max_time_limit":10,
 "timestamp":"<ts14>","scene":1,"ver":"2.0","source":"wx"}
```

| 参数 | 说明 |
|---|---|
| `termcode` | **设备上二维码右侧/设备显示的 6 位数字** |
| `max_fare_limit` | 来自 `zfbquerylimit` 的 `max_fare_limit`（分） |
| `max_time_limit` | 来自 `zfbquerylimit` 的 `max_time_limit`（分钟） |
| `scene` | 固定 `1` |
| `paycode` | 普通校园卡账户传 `null` / 不传；云闪付支付时传默认支付码（`defaultPayment.paycode`）；合约代扣用户传 `"9999"`（此时先调 `getposworktype`） |

成功响应 `data` 示例结构：

```json
{"result":"0","data":{
  "termid":"<终端ID>","recno":"<记录号>",
  "opresult":"0","opmsg":"",
  "start_opdt":"2026-12-20 03:10:00","current_opdt":"2026-12-20 03:10:00"
}}
```

`opresult` 判定：

| `opresult` | 含义 | 处理 |
|---|---|---|
| `"0"` | 开阀成功 | 保存 `termid`、`recno`、`start_opdt`、`current_opdt`，进入使用中页面并开始 5 秒轮询 |
| `"2"` | 指令已下发，处理中 | 立即轮询 `zfbgetcontroltermbyrecno` 确认，直到 `opresult=="0"` 或 `term_status=="1"` |
| `"9"` | 开阀失败：他人正在使用 | 提示换空闲设备 |
| `"10"` | 账户余额不足 | 提示充值 |
| `"1"` / 其他 | 开阀失败 | 提示 `opmsg`；`term_status` 为 2 或 4 时 H5 会建议改用蓝牙开阀 |

扫码开阀 `zfbscanopenvalve`：

```json
{"cmd":"zfbscanopenvalve","outid":"<outid>","qrcontent":"<扫码结果最后一段>",
 "max_fare_limit":1000,"max_time_limit":10,"timestamp":"<ts14>","scene":1}
```

- 扫码得到的内容按 `_` 分割，取**最后一段**作为 `qrcontent`，其余字段和返回同 `zfbtermcodeopenvalve`。

### 4.4 使用中轮询 `zfbgetcontroltermbyrecno`

```json
{"cmd":"zfbgetcontroltermbyrecno","outid":"<outid>",
 "termid":"<termid>","recno":"<recno>","limittype":2,
 "timestamp":"<ts14>","ver":"2.0","source":"wx"}
```

- 前端每 **5 秒** 调一次。
- 关键返回字段（`data`）：

| 字段 | 含义 |
|---|---|
| `end_type` | 是否结束（`"0"` 表示仍在进行，非 `"0"` 表示已结束/异常结束） |
| `term_status` | 终端状态：`1` 正常/使用中；`0` 空闲；`2`/`4` 异常；`3` 他人使用中（具体以实际返回为准） |
| `opresult` | 操作结果 |
| `opmsg` | 操作信息 |
| `start_opdt` / `current_opdt` | 开始时间 / 当前时间 |

- **仍在用水**：`end_type == "0"` 且 `term_status == "1"`。
- 一旦 `end_type != "0"` 或 `term_status != "1"`，说明用水结束（如余额耗尽、到时限自动停、设备异常等），跳成功页。此时可直接把轮询到的数据当作结果。

### 4.5 结束用水：关阀 `zfbtermcodeclosevalve`

```json
{"cmd":"zfbtermcodeclosevalve","outid":"<outid>",
 "termid":"<termid>","recno":"<recno>",
 "timestamp":"<ts14>","ver":"2.0","source":"wx"}
```

- 成功：`result == "0"` 且 `data.opresult == "0"` → 关阀成功（成功页只显示“关阀成功，您的用水信息请稍后在消费明细中查询”，具体扣费要之后用 `getwaterconsume` 查）。
- 处理中：`opresult == "2"` → 进入关阀确认轮询。

关阀确认轮询（仍用 `zfbgetcontroltermbyrecno`，不带 `limittype`）：

```json
{"cmd":"zfbgetcontroltermbyrecno","outid":"<outid>",
 "termid":"<termid>","recno":"<recno>","timestamp":"<ts14>"}
```

前端逻辑：每 1 秒一次，前几次只要 `opresult == "0"` 即算成功；后续最多约 5 次检查 `term_status == "0"` 视为关阀完成；否则提示「关阀失败」。

- 失败时：`result != "0"` 时提示「关阀失败！（message）」。

### 4.6 查用量记录（事后核对）

用水结束后的扣费记录用 `getwaterconsume` 查（详见 `完美校园接口说明.md` 5.4 节）：

```json
{"cmd":"getwaterconsume","outid":"<outid>","page_index":1,"month":"2026-12","page_rows":50,
 "timestamp":"<ts14>","ver":"2.0","source":"wx"}
```

返回记录里的 `modname` 是设备位置，`sum_use`（升）、`sum_time`（秒）、`opfare`（元）、`status` 等可用于核对本次用水。

其他相关命令（前端出现过，本文未展开）：

- `zfbgetbathroomlist`、`getbathroombyname`、`zfbskorderbathroom`、`zfbrevokeorderbathroom`：公共浴室/宿舍淋浴的预约类功能。
- `getnopayconsume`、`getwaternopaydetail`、`getWaterNoPayTotal`：未扣费/待支付记录。

---

## 5. 完整调用顺序（状态机）

```text
entrance（换 JSESSIONID / outid / uuid）
   │
   ├─ zfbgetcustoddfare ──────────────► 余额 oddfare（元）
   ├─ zfbquerylimit(limittype=2) ─────► max_fare_limit(分) / max_time_limit(分)
   │
   ├─ zfbtermcodeopenvalve(termcode=6位码, 限额)
   │       │
   │       ├─ opresult "0" ──► 开阀成功，拿到 termid/recno/start_opdt/current_opdt
   │       ├─ opresult "2" ──► 轮询 zfbgetcontroltermbyrecno 直到成功/失败
   │       ├─ opresult "9" ──► 他人正在使用
   │       ├─ opresult "10" ─► 余额不足
   │       └─ 其他 ──────────► 开阀失败（看 opmsg；必要时改用蓝牙）
   │
   ├─ 使用中：每 5s 调 zfbgetcontroltermbyrecno(limittype=2)
   │       直到 end_type != "0" 或 term_status != "1"（自动结束）
   │
   └─ 用户点结束：zfbtermcodeclosevalve(termid, recno)
           ├─ opresult "0" ──► 关阀成功
           └─ opresult "2" ──► 每 1s 轮询 zfbgetcontroltermbyrecno
                              直到 opresult=="0" 或 term_status=="0"
```

---

## 6. 最小 Python 示例（参考实现）

> 需先完成第 2 节的 `entrance`，拿到 `jsessionid`、`outid`、`uuid`。`encrypt` 头与 `param` 规则同 `完美校园接口说明.md` 第 5 节。

```python
import base64, json, time, requests
from cryptography.hazmat.primitives.ciphers import Cipher, algorithms, modes
from cryptography.hazmat.primitives import padding

KEY = b"wanmeixiaoyuan11"

def aes_ecb_b64(msg: str) -> str:
    p = padding.PKCS7(128).padder()
    data = p.update(msg.encode()) + p.finalize()
    e = Cipher(algorithms.AES(KEY), modes.ECB()).encryptor()
    return base64.b64encode(e.update(data) + e.finalize()).decode()

class HotWater:
    def __init__(self, outid, uuid, jsessionid, source="wx"):
        self.outid, self.uuid = outid, uuid
        self.source = source
        self.http = requests.Session()
        self.http.cookies.set("JSESSIONID", jsessionid)
        self.url = "https://vwater.59wanmei.com/usewater/api/use/water/h5/WXInvokFront/"

    def call(self, cmd, **extra):
        ts = str(int(time.time() * 1000))
        param = {"cmd": cmd, "ver": "2.0", "source": self.source, "outid": self.outid, **extra}
        r = self.http.post(
            self.url,
            data={"param": json.dumps(param, ensure_ascii=False, separators=(",", ":")),
                  "source": self.source},
            headers={"encrypt": aes_ecb_b64(f"{self.uuid}-{ts}"), "timestamp": ts, "uuid": self.uuid,
                     "Content-Type": "application/x-www-form-urlencoded;charset=UTF-8",
                     "Origin": "https://xqh5.17wanxiao.com", "Referer": "https://xqh5.17wanxiao.com/"},
            timeout=20,
        )
        j = r.json()
        body = j.get("body")
        if isinstance(body, str):
            body = json.loads(body)
        return body if body is not None else j

def ts14():
    return time.strftime("%Y%m%d%H%M%S")

# 1. 余额与热水限额
bal = hw.call("zfbgetcustoddfare", timestamp=ts14())
limit = hw.call("zfbquerylimit", limittype=2, timestamp=ts14())
data = limit["data"]
max_fare, max_time = data["max_fare_limit"], data["max_time_limit"]

# 2. 6 位终端码开阀
open_res = hw.call("zfbtermcodeopenvalve",
                   termcode="123456", paycode=None,
                   max_fare_limit=max_fare, max_time_limit=max_time,
                   scene=1, timestamp=ts14())
d = open_res.get("data") or {}
if open_res.get("result") != "0" or open_res.get("opresult") not in ("0", "2"):
    raise RuntimeError(open_res.get("message") or open_res.get("opmsg") or "open failed")

# 3. 使用中每 5 秒轮询
while True:
    st = hw.call("zfbgetcontroltermbyrecno", termid=d["termid"], recno=d["recno"],
                 limittype=2, timestamp=ts14())
    dd = st.get("data") or {}
    if dd.get("end_type") != "0" or dd.get("term_status") != "1":
        break
    time.sleep(5)

# 4. 关阀
close_res = hw.call("zfbtermcodeclosevalve", termid=d["termid"], recno=d["recno"], timestamp=ts14())
cd = close_res.get("data") or {}
if cd.get("opresult") == "2":
    for _ in range(6):
        time.sleep(1)
        st = hw.call("zfbgetcontroltermbyrecno", termid=d["termid"], recno=d["recno"], timestamp=ts14())
        sd = st.get("data") or {}
        if sd.get("opresult") == "0" or sd.get("term_status") == "0":
            break
```

> 注意：上面 `hw` 需要先由 `entrance` 初始化；`open`/`close` 是**会真实出水、真实扣费**的写操作，调试时先用余额和限额查询确认 `session` 有效。

---

## 7. 错误码与异常处理

| 现象 | 原因 | 处理 |
|---|---|---|
| `{"code":500,"msg":"运行时异常:null"}` | `param.timestamp` 位数不对（用了 12 位）或 cmd/参数缺失 | 改用 14 位 `YYYYMMDDHHMMSS` 重试 |
| `result` 非 `"0"` | 业务失败，看 `message` | 按提示处理 |
| `opresult == "9"` | 他人正在使用 | 换空闲设备 |
| `opresult == "10"` | 账户余额不足 | 先充值 |
| `opresult == "2"` | 开阀/关阀指令下发后异步处理 | 轮询 `zfbgetcontroltermbyrecno` 确认 |
| `term_status == 3` | 他人使用中 | 换设备 |
| `term_status == 2` / `4` | 设备异常 | H5 建议改用蓝牙开阀 |
| `opmsg == "采集接收成功"` | 指令已接收但未确认 | 提示重新扫码或在终端确认 |
| 轮询中 `end_type != 0` 或 `term_status != 1` | 用水自动结束（到限时/限费/异常） | 停止轮询，展示结束结果 |
| 关阀轮询一直不满足完成条件 | 关阀失败 | 提示「关阀失败，请稍后再试」 |

---

## 8. 字段速查

### 开阀/关阀/状态查询的通用 `data`

| 字段 | 出现接口 | 说明 |
|---|---|---|
| `termid` | open / 状态 / close | 终端 ID |
| `recno` | open / 状态 / close | 记录号，后续轮询和关阀必带 |
| `opresult` | open / close / 状态 | 操作结果码（`0` 成功，`2` 处理中，`9` 占用，`10` 余额不足，`1` 失败） |
| `opmsg` | open / close / 状态 | 操作信息 |
| `term_status` | close / 状态 | 终端状态 |
| `end_type` | 状态 | 是否结束（`0` 未结束） |
| `start_opdt` | open / 状态 | 开始时间 |
| `current_opdt` | open / 状态 | 当前时间 |

### 余额与限额

| 字段 | 接口 | 说明 |
|---|---|---|
| `oddfare` | `zfbgetcustoddfare` | 余额，元，字符串 |
| `max_fare_limit` | `zfbquerylimit` | 最大金额，分 |
| `max_time_limit` | `zfbquerylimit` | 最大时长，分钟 |
| `watermaxfare` / `watermaxtime` | `zfbquerylimit` | 热水展示用最大金额（元）/ 时长（分钟） |
| `showermaxfare` / `showermaxtime` | `zfbquerylimit` | 公共浴室展示值 |
| `dormshowermaxfare` / `dormshowermaxtime` | `zfbquerylimit` | 宿舍淋浴展示值 |

---

## 9. 数据来源与验证状态

- **协议、命令名、参数、判定逻辑**：来自 `water__app.89ec9fbfe4bf5925b116.js`（智慧用水 H5 打包脚本）与 App 真实抓包 `ncp_unpack/capture/h5.log`。
- **已实测（抓包中真实 App 返回）**：`zfbgetcustoddfare` → `oddfare="3.94"`；`zfbquerylimit` limittype=1/2/3 的限额值（本文引用 limittype=2 的返回）。
- **未在线调用验证**：`zfbtermcodeopenvalve`、`zfbscanopenvalve`、`zfbgetcontroltermbyrecno`、`zfbtermcodeclosevalve` 属于会真实出水扣费的写操作，本文参数与返回字段按 H5 前端代码整理，**上线前请用余额充足的账号自测一次**。
- 相关脚本：入口与查询封装见 `ncp_unpack/water_api.py`；独立查询脚本见 `examples/drink_water.py`。
