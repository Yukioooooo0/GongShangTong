# 完美校园 · 校园卡充值接口说明文档

本文档整理完美校园（`com.newcapec.mobile.ncp`）**校园卡充值**相关接口：查充值渠道 → 创建充值订单 → 拉起支付，以及银行卡直充（圈存/代扣）的 `GetToken → S01034 → T01007` 流程。

> 协议底座（`exchangeSecretkey`、3DES、`campusSign`、`token` 静默重登）与 `完美校园接口说明.md` 完全一致，本文不再重复展开，只写充值的业务差异。

---

## 1. 它是什么

充值没有独立域名，所有请求都走已有的原生业务通道：

```http
POST https://app.17wanxiao.com/campus/service_iface46/servicenew.action
```

服务号（`service`）上分为两条线：

| 线路 | 用途 | service / command |
|---|---|---|
| **第三方支付充值** | 微信 / 支付宝 / 银盛 H5 等渠道，跳第三方收银台 | `SY_CZ_NEW001`（渠道列表）、`SY_CZ002`（下单） |
| **银行卡直充** | 绑定银行卡直接扣款（圈存/银行代扣） | `1001` 下的 `GetToken`、`S01034`、`T01007` |

**重要事实：**协议只能完成"查渠道 + 创建订单"，**不能自己完成付款**。第三方充值下单后返回支付参数，由 App 里的 `NewCapPay` 支付 SDK / 微信 / 支付宝收银台收款；银行卡直充则真实扣银行卡。本篇只实际调用了只读接口，**没有发起过真实下单或扣款**。

---

## 2. 前置条件

### 2.1 已登录的会话

调用前需要按 `完美校园接口说明.md` 第 2 节拿到：
- `session`（changeKey 得到）
- 登录态对应的 `token`（token 静默重登用）
- `userid`、`customerid`（App 用户 id，如 `<已脱敏>`）、`name`、`deviceId`

### 2.2 本账号实测的登录态字段

`loginnew.action` 返回的 `user` 对象里，与充值直接相关的字段：

| 字段 | 实测值 | 含义 |
|---|---|---|
| `haveThirdPay` | `true` | 是否开通第三方支付充值 |
| `hasRecharge` | `false` | 是否开通银行卡充值 |
| `caskDesk` | `true` | 是否收银台模式；为 true 时第三方下单要带 `type: "4"` |
| `type` | `0` | 卡类型，对应请求里的 `idType` |
| `ecardCustomerid` | `"<已脱敏>"` | **校园卡侧**的客户号（与 App 的 `customerid=<已脱敏>` 不是同一个，银行卡签名用这个） |
| `ecardOutid` | `"<已脱敏>"` | 学号/卡用户号 |
| `dpcode` | `"00000000"` | 卡商户/终端编码，银行卡签名用 |
| `cardType` | `"1"` | 卡类型标识 |
| `goRechargeSeat` | `{enabled:true, url:"wanxiao://17wanxiao.com?page=chargeMoney"}` | 首页"去充值"入口 |

### 2.3 外层请求结构

与其他原生请求一致，`data` 与 `dataValue` 放同样内容：

```json
{
  "appcode": "M002",
  "customerid": <已脱敏>,
  "data": { "...": "..." },
  "dataValue": { "...": "..." },
  "deviceId": "<uuid>",
  "name": "<姓名>",
  "nfcEnable": false,
  "qudao": "xiaomi",
  "requestMethod": "service_iface46/servicenew.action",
  "screenHeight": 1920,
  "screenWidth": 1080,
  "service": "<service 号>",
  "serviceData": "<同 service>",
  "systemType": "android",
  "telphoneinfo": "12",
  "telphonemodel": "SM-S9280",
  "userid": <已脱敏>,
  "versioncode": "1050837101",
  "versionname": "5.8.37"
}
```

---

## 3. 命令总览

| 线路 | service | command / 说明 | 作用 | 实测状态 |
|---|---|---|---|---|
| 第三方 | `SY_CZ_NEW001` | 无 command，data 为查询条件 | 查第三方充值渠道列表 | ✅ 实测通过 |
| 第三方 | `SY_CZ002` | 无 command，data 为订单参数 | 创建充值订单，返回支付参数 | 📄 仅反编译整理 |
| 银行卡 | `1001` | `GetToken` | 取一次性 token（23 位） | ✅ 实测通过 |
| 银行卡 | `1001` | `S01034` | 查可选银行卡列表 | ✅ 实测通过 |
| 银行卡 | `1001` | `T01007` | 银行卡扣款 | 📄 仅反编译整理 |

---

## 4. 第三方支付充值（SY_CZ_NEW001 → SY_CZ002）

### 4.1 查充值渠道 `SY_CZ_NEW001`

**请求 data：**

```json
{
  "userappcfg_id": 0,
  "ver": 2,
  "idType": 0
}
```

| 字段 | 来源 | 说明 |
|---|---|---|
| `idType` | 登录返回的 `type` | 卡类型，本账号为 `0` |
| `ver` | 固定 `2` | 接口版本 |
| `userappcfg_id` | 多卡用户的配置 id，单卡填 `0` | |
| `type` | 仅 `caskDesk=true` 时带，固定 `"4"` | 收银台标识；本账号 `caskDesk=true`，但实测不带 `type` 也能返回 |

**实测响应（本账号，2026-12-21）：**

```json
{
  "data": {
    "gateways": [
      {
        "accountid": 1,
        "gateway_icon": "https://open.ysepay.com/favicon.ico",
        "payType": "wappay",
        "popupflag": "false",
        "gateway_type": "wappay_2602",
        "gateway_id": "92602",
        "isPrepay": "true",
        "gateway_name": "银盛H5"
      }
    ]
  },
  "code_": 0,
  "result_": true,
  "message_": "成功"
}
```

`gateways[]` 字段：

| 字段 | 含义 |
|---|---|
| `gateway_id` | 支付渠道 id，下单时要原样回传 |
| `gateway_name` | 显示名称（如"银盛H5"） |
| `gateway_type` | 渠道类型（如 `wappay_2602`） |
| `payType` | 支付形态（`wappay` 等） |
| `isPrepay` | 是否预支付，下单时回传 |
| `popupflag` | 是否弹窗，下单时回传 |
| `gateway_icon` | 图标 URL |
| `accountid` | 账户 id |

App 端对应结构还有 `gateway_disable`、`payWayDesc`、`labelInfo`、`extendedInfo`（含 `bank_card_white_list_flag`、`page_prompt`、`checkBankNoUrl`），当前账号响应里未出现。另外响应对象里的 `gateways` 在代码里是通过 `data.gateways` 解析的；`data` 里可能还有用于推广位的字段（本账号未返回）。

### 4.2 创建充值订单 `SY_CZ002`

**请求 data（字段来自 `ThirdChargeReqData.getDataValue()`）：**

```json
{
  "opfare": "10",
  "gateway_id": "92602",
  "gateway_type": "wappay_2602",
  "type": "4",
  "userappcfg_id": 0,
  "ver": 2,
  "idType": 0,
  "isPrepay": true,
  "popupflag": false
}
```

| 字段 | 类型 | 说明 |
|---|---|---|
| `opfare` | string | 充值金额，单位**元**（如 `"10"`、`"50.5"`） |
| `gateway_id` | string | 4.1 返回的 `gateway_id` |
| `gateway_type` | string | 4.1 返回的 `gateway_type` |
| `type` | string | 收银台模式下为 `"4"`（来自 `caskDesk`） |
| `userappcfg_id` | long | 多卡配置 id，单卡 0 |
| `ver` | int | 固定 `2` |
| `idType` | int | 登录返回的 `type`（本账号 0） |
| `isPrepay` | boolean | 4.1 返回的 `isPrepay`（该渠道为 `true`） |
| `popupflag` | boolean | 4.1 返回的 `popupflag`（该渠道为 `false`） |

> 反编译类 `ThirdChargeReqData` 里还有一个 `wx_return_url` 字段，但当前版本 `getDataValue()` 并没有把它放进请求，实际请求不需要带。

**响应结构（来源：`ChargeOrderResult` + `ThirdWayOrderInfo` + `ExDataInfo`）：**

```json
{
  "data": "{ ...ThirdWayOrderInfo... }",
  "exData": "{ ...ExDataInfo... }",
  "code_": 0,
  "result_": true,
  "message_": "成功"
}
```

`data`（订单信息 `ThirdWayOrderInfo`）常见字段：

| 字段 | 说明 |
|---|---|
| `order_no` | 平台订单号 |
| `pay_order_no` | 支付平台订单号 |
| `olid` / `merchant_olid` | 订单流水号 |
| `total_fee` | 订单金额（元） |
| `sign` | 支付签名 |
| `action` | 吊起支付动作的标识（App 设为 `ly_pay` 一类常量） |
| `app_id` | 支付应用 id |
| `acccode` / `accdescrp` | 支付账户编码/描述 |
| `gateway_id` / `gateway_type` | 支付渠道（回填） |
| `ver` | 版本 |
| `wx_return_url` | 微信支付回跳地址（可空） |
| `extJson` | 支付扩展参数（JSON 字符串） |
| `page_prompt`、`checkBankNoUrl`、`bank_card_white_list_flag` | 渠道附加信息（可空） |

`exData`（`ExDataInfo`）字段：`pay_order_no`、`wx_return_url`、`extJson`、`isPrepay`、`popupflag`。

### 4.3 下单之后：付款在协议之外

App 拿到订单后并不是再调一个接口就"充值成功"，而是：

1. 组装 `ThirdWayOrderInfo`（合并 `exData` 里的 `pay_order_no`、`wx_return_url`、`extJson`，再加上渠道的 `gateway_id/gateway_type/payType`、`action`）；
2. 调用 `NewCapPay.d(context, orderInfo, REQUESTCODE_THIRDPAY)`：
   - 先检查网络，再下载/调起支付插件 `DownPayFile`（一个独立支付 SDK 包）；
   - 之后由 SDK / 微信 / 支付宝 / 银盛收银台真正扣款；
   - 返回结果通过广播 `NewCapPay.h / i / j` 通知页面（成功、取消、失败）。
3. 平台侧收到支付渠道回调后才会给校园卡入账。

所以：**只靠 `SY_CZ002` 只能生成待支付订单**，不付钱不会到账。协议可以用于：查渠道、算金额、生成订单号做对账，但付款环节绕不开真实支付渠道。

---

## 5. 银行卡直充（service=1001）

银行卡直充与查余额共用 `service=1001`，`command` 不同。

### 5.1 取一次性 Token `GetToken`

**请求 data：**

```json
{"param": {}, "command": "GetToken", "subAppId": "102", "userAppCfgId": 0}
```

**实测响应：**

```json
{"code_":0,"result_":true,"body":"{\"_result\":true,\"_message\":\"20261221214908354094545\",\"_code\":0}","message_":"成功"}
```

注意：token 在 **`body` 字符串里的 `_message`**，不是外层的 `message_`（外层永远是"成功"）。格式为 23 位数字，前 14 位像时间戳，后 9 位是随机/校验段。

### 5.2 查银行卡列表 `S01034`

需要先用 token 算签名：

```text
diff = int(token[0:14]) - int(token[14:])
key  = MD5( dpcode + ecardCustomerid + str(diff) ).hexdigest()
```

- `dpcode`：登录返回的 `dpcode`（本账号 `00000000`）
- `ecardCustomerid`：登录返回的 `ecardCustomerid`（本账号 `<已脱敏>`）

**请求 data：**

```json
{"param": {"key": "<key>"}, "command": "S01034", "subAppId": "102", "userAppCfgId": 0}
```

**实测响应（本账号）：**

```json
{
  "code_": 0, "result_": true,
  "body": "{\"_result\":true,\"data\":[{\"number\":\"000****0000\",\"qytype\":1,\"bankSn\":1,\"bankPhoto\":\"https://server.59wanmei.com/campus/~/bankPhoto/d7e89bb7-c1aa-4ca5-80d8-9d1ef3ceffa7.png\",\"qyzjhm\":\"<身份证号已脱敏>\",\"bankName\":\"工商银行\",\"id\":103}],\"_code\":0,\"totalCount\":1}",
  "message_": "成功"
}
```

银行卡字段：

| 字段 | 说明 |
|---|---|
| `id` | 银行渠道 id（本账号为 `103`），扣款时当 `bankId` 用 |
| `bankName` | 银行名称（工商银行） |
| `number` | 脱敏卡号/账号 |
| `qytype` | 签约类型 |
| `bankSn` | 银行序号 |
| `qy...`/`qyzjhm` | 签约证件号（返回里是完整身份证，注意脱敏） |
| `bankPhoto` | 银行图标 |

> 本账号 `hasRecharge=false`，但 `GetToken` 和 `S01034` 依然能返回一张工商银行卡；能否真的扣款取决于是否已签约代扣（`T01007` 会校验）。

### 5.3 银行卡扣款 `T01007`

> 此命令会**真实从银行卡扣钱**，本文档未调用，仅按反编译代码整理。

**请求 data：**

```json
{
  "param": {
    "bankId": "103",
    "money": "10",
    "md5password": "<MD5(银行卡密码)>",
    "key": "<md5>"
  },
  "command": "T01007",
  "subAppId": "102",
  "userAppCfgId": 0
}
```

签名公式（`bankPay` 方法）：

```text
md5 = MD5( dpcode + ecardCustomerid + bankId + money + str(int(token[0:14]) - int(token[14:])) ).hexdigest()
```

- `bankId`：5.2 返回的 `id`
- `money`：充值金额（元，字符串）
- `md5password`：`MD5(银行卡交易密码)`
- `key`：上面的 `md5`
- 注意每次扣款前都要重新 `GetToken`，token 是一次性的/短时效的。

**响应处理（`QuancunResult`）：**
- `toUrl` 非空：成功并携带跳转地址（`onSuccess`）
- `code == 100604`：成功（弹出积分/提示条）
- 其他：按 `message_` 报错（余额不足、密码错误、未签约、超限等）

### 5.4 银行卡直充调用顺序

```text
GetToken (拿 23 位 token)
   ├─ 用 token 算 md5 → S01034 查银行卡列表（拿 bankId）
   └─ 用 token 算 md5（带 bankId+money） → T01007 扣款
```

`S01034` 和 `T01007` 共用同一个 token；如果 S01034 之后再取一次 token，要用新的 token 重算 `T01007` 的 md5。

---

## 6. 两条线路怎么选

| 判断条件 | 说明 |
|---|---|
| `haveThirdPay == true` | 展示第三方充值（`SY_CZ_NEW001` 返回的 `gateways`） |
| 渠道 `payType == "wappay"` | H5 收银台支付，App 里最终由支付 SDK 打开 |
| `hasRecharge == true` | App 才展示银行卡充值入口；但接口本身在 `false` 时也能查列表 |
| `caskDesk == true` | 第三方下单 `data.type = "4"` |
| `idType` | 用登录返回的 `type`（本账号 0），不要自己猜 |

---

## 7. 最小 Python 示例（只读：查充值渠道）

复用 `ncp_unpack/protocol.py` 的 `Client`（changeKey + 3DES + campusSign + token 登录）：

```python
import hashlib, json, sys
sys.path.insert(0, "ncp_unpack")
from protocol import Client

st = json.load(open("ncp_unpack/session_state.json", encoding="utf-8"))
c = Client()
c.change_key()

ok, u = c.login_by_token(st["token"], st["userid"], st["mobile"], st["deviceId"])
if not ok:
    raise SystemExit("token 已过期，需要短信登录刷新 token")

def svc(service, data):
    d = {
        "appcode": "M002", "customerid": st["customerid"],
        "data": data, "dataValue": data,
        "deviceId": st["deviceId"], "name": st["name"], "nfcEnable": False,
        "qudao": "xiaomi", "requestMethod": "service_iface46/servicenew.action",
        "screenHeight": 1920, "screenWidth": 1080,
        "service": service, "serviceData": service,
        "systemType": "android", "telphoneinfo": "12", "telphonemodel": "SM-S9280",
        "userid": st["userid"], "versioncode": "1050837101", "versionname": "5.8.37",
    }
    r, sign_ok = c.request("service_iface46/servicenew.action", d)
    obj = json.loads(r.text)
    plain = c._3des_decrypt(obj["data"]).decode("utf-8") if isinstance(obj.get("data"), str) else r.text
    return json.loads(plain)

# 1) 第三方充值渠道列表
print(json.dumps(svc("SY_CZ_NEW001", {"userappcfg_id": 0, "ver": 2, "idType": 0}), ensure_ascii=False, indent=2))

# 2) 银行卡列表（只读）
r = svc("1001", {"param": {}, "command": "GetToken", "subAppId": "102", "userAppCfgId": 0})
tok = json.loads(r["body"])["_message"]
diff = int(tok[:14]) - int(tok[14:])
key = hashlib.md5((u["dpcode"] + u["ecardCustomerid"] + str(diff)).encode()).hexdigest()
print(json.dumps(svc("1001", {"param": {"key": key}, "command": "S01034", "subAppId": "102", "userAppCfgId": 0}), ensure_ascii=False, indent=2))
```

完整的可运行探测脚本见 `ncp_unpack/probe_recharge.py`。**不要**在里面直接调 `SY_CZ002` / `T01007`——前者会生成真实待支付订单，后者会真实扣银行卡。

其他要求：
- 每次 `change_key()` 后 `session` 会变，必须用新 `session` 发业务请求；旧 session 只对旧的 `token` 有效。
- token 静默登录成功后，登录响应里的新 `token` 建议写回 `session_state.json`（`probe_recharge.py` 已做）。
- 响应验签：用响应头里的 `campusSign` 和 `SHA256(response.body)` 比对，不一致说明被改写或抓包异常。

---

## 8. 错误排查

| 现象 | 可能原因 | 处理 |
|---|---|---|
| `SY_CZ_NEW001` 返回 `gateways: []` 或 `result_=false` | 学校/账户未开通第三方充值，或 `idType` 传错 | 用登录返回的 `type` 作 `idType`；检查 `haveThirdPay` |
| `SY_CZ002` 下单失败提示金额非法 | `opfare` 必须是字符串元，可能有最小/最大/步长限制 | 参照 App 金额选项：10/20/50/100 等整数元 |
| `SY_CZ002` 提示渠道不可用 | `gateway_id/gateway_type` 与 `SY_CZ_NEW001` 返回不一致，或 `type` 未带 | 原样回传渠道字段；`caskDesk=true` 时带 `type:"4"` |
| `S01034` 提示签名错误 | md5 拼接用了 App 的 `customerid=<已脱敏>` 而不是 `ecardCustomerid=<已脱敏>`，或 token 取成了外层 `message_` | 用 `dpcode + ecardCustomerid + diff`，token 从 `body._message` 取 |
| `GetToken` 成功但 token 看起来是"成功" | 取了外层 `message_` | 解析 `body` 里的 `_message` |
| `T01007` 提示未签约/余额不足/密码错误 | 未开通银行卡代扣（本账号 `hasRecharge=false`）或密码 md5 不对 | `md5password = MD5(原始交易密码)`，不是卡号或手机号 |
| 充值成功但余额没变 | 第三方支付尚未回调入账，或订单未支付 | 稍等重新查余额（`1001/S01004`）；第三方需等渠道回调 |
| 返回 `100600` | 单端登录互踢 | 用最新 `token` 重新 `token` 静默登录换 `session` |

---

## 9. 字段速查

### 9.1 第三方充值

| 位置 | 字段 | 说明 |
|---|---|---|
| `SY_CZ_NEW001` 请求 | `userappcfg_id` / `ver` / `idType` / `type` | 见 4.1 |
| `SY_CZ_NEW001` 响应 | `data.gateways[]` → `gateway_id` / `gateway_name` / `gateway_type` / `payType` / `isPrepay` / `popupflag` | 见 4.1 |
| `SY_CZ002` 请求 | `opfare` / `gateway_id` / `gateway_type` / `type` / `userappcfg_id` / `ver` / `idType` / `isPrepay` / `popupflag` | 见 4.2 |
| `SY_CZ002` 响应 | `data` → `ThirdWayOrderInfo`；`exData` → `ExDataInfo` | 见 4.2 |

### 9.2 银行卡直充

| 位置 | 字段 | 说明 |
|---|---|---|
| `GetToken` | 响应 `body._message` | 23 位 token |
| `S01034` 请求 | `param.key` | `MD5(dpcode+ecardCustomerid+diff)` |
| `S01034` 响应 | `body.data[]` → `id` / `bankName` / `number` / `qytype` / `bankSn` | 见 5.2 |
| `T01007` 请求 | `param.bankId` / `money` / `md5password` / `key` | 见 5.3 |
| `T01007` 响应 | `toUrl` / `code_ == 100604` / `message_` | 成功判断 |

---

## 10. 数据来源与验证状态

| 内容 | 来源 | 状态 |
|---|---|---|
| `SY_CZ_NEW001` 请求与响应 | 2026-12-21 实测（账号 <已脱敏> / 卡户 <已脱敏>） | ✅ 实测 |
| `GetToken` + `S01034` 及 md5 公式 | 2026-12-21 实测，响应一致 | ✅ 实测 |
| `SY_CZ002` 请求字段与响应结构 | 反编译 `ThirdChargeReqData` / `EcardRechargeBusiness` / `ChargeOrderResult` / `ThirdWayOrderInfo` | 📄 仅代码 |
| `T01007` 字段与成功码 `100604` | 反编译 `EcardRechargeBusiness.bankPay` | 📄 仅代码 |
| 字符串字面量（`SY_CZ_NEW001`、`SY_CZ002`、`T01007`、`GetToken` 等） | frida 调用 `StubApp.getString2` 运行时解密 | ✅ 实测 |
| 支付 SDK（`NewCapPay`）收尾 | 反编译 `NewCapPay` / `EcardChargePaywayActivity` | 📄 仅代码 |

**没有验证的部分：** 未调用 `SY_CZ002`（会创建待支付订单）、未调用 `T01007`（会真实扣银行卡）、未完整走支付 SDK 收银台；两条线下单/扣款后的实际到账时延未测。

---

## 11. 相关文档

- `完美校园接口说明.md`：`exchangeSecretkey`、3DES、`campusSign`、`token` 静默重登、余额查询 `S01004`
- `热水使用接口说明.md`：智慧用水热水（`zfb*`）开阀流程
- `蓝牙洗浴接口说明.md`：蓝牙水控帧协议与前端状态机
- `ncp_unpack/probe_recharge.py`：本文章节 4.1、5.1、5.2 的可运行只读探测脚本
