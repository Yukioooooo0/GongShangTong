# 请假平台接口文档（学生端 banpai-stu）

探索日期：2026-12-21（两轮只读探索，未提交任何请假/销假、未改数据）
状态：**接口形状已摸清**（页面 JS + 模板字段）；列表/详情的真实响应未实测，
因为业务接口需 JWT 参数而探索时只有会话 Cookie，字段以页面模板为准。

## 基础

- Base URL：`http://221.176.144.130:9980/banpai-stu/`
- 前端：layui + EasyWeb iframe，jQuery 定制版（`$.majax` 封装）
- 响应形状统一：`{success: bool, msg: string, data: ..., code: int, count: int}`，
  成功 `code==200`；参数缺失 `code==300, msg="参数丢失"`。
- 所有业务接口都是 **POST + application/x-www-form-urlencoded**，且必须带 `jwt` 参数。

## 登录与鉴权（已验证）

```
POST /banpai-stu/login/login
Body: number=<学号>&password=<密码>
```

| code | 含义 | 前端行为 |
|---|---|---|
| 200 | 登录成功，`data` 为 JWT 字符串 | 存 `localStorage.jwt`，跳 `/tz/home` |
| 1001 | 需先改密，`data` 为 JWT | 跳 `/tz/updatePassword` |
| 300 | 密码错误 | 弹窗提示 |

**双重鉴权，两样都要**：

1. 服务端同时下发会话 Cookie `JSESSIONID`（Path=/banpai-stu）。页面路由靠它：
   无 Cookie 时除 `/tz/login` 和静态资源外全部 302 跳登录页。
2. 业务接口靠 POST 参数 `jwt`（登录返回的 JWT，HS256，payload 含
   `number/sub/iss/id/iat/exp/jti`，有效期 2 小时）。不带或空 jwt 返回
   `code 300 参数丢失`；JWT 放 header/cookie/query 均无效（第一轮已逐一试过）。

App 实现：登录后同时保存 JSESSIONID（HTTPCookieStorage）与 JWT；
JWT 过期（2h）或页面 302 时用保存的学号密码重新登录。
退出：`POST /login/logout`（无参）。改密：`GET /login/updatePass?oldPassword=...`
（首页 JS 里出现，未深挖）。

## 页面路由（均需会话 Cookie）

| 路由 | 页面 |
|---|---|
| `/tz/login` | 登录 |
| `/tz/home` | 首页（个人信息 + 我的应用） |
| `/tz/approval?xqId=<学期id>` | 请假列表 |
| `/tz/AskForLeave`（可带 `?id=` 预填再次提交） | 发起请假 |
| `/tz/leaveDetail?id=` | 请假详情（待审批/已撤销/被驳回/审批中） |
| `/tz/leaveInfo?id=` | 请假详情（已通过，含审批信息） |
| `/tz/cancellation?xqId=` | 销假列表 |
| `/tz/xjdxj?id=` | 待销假详情（提交销假申请） |
| `/tz/xjdsh?id=` | 销假待审批/已通过详情 |
| `/tz/xjych?id=` | 销假已撤销/被驳回详情（再次提交） |
| `/tz/lesson?xqId=` | 课表（同平台，待探索） |
| `/tz/attendance?xqId=` | 点名考勤（`call_over==1` 才显示） |
| `/tz/bx?xqId=` / `/tz/ts?xqId=` | 报修 / 投诉（待探索） |

## 个人信息

```
POST /login/stuinfo
Body: jwt=<jwt>
```

`data` 字段（首页 JS 使用）：`name` 姓名、`sex` 性别、`njmc` 年级名称、
`yxmc` 院系名称、`zymc` 专业名称、`bjmc` 班级名称、`school_number` 学号、
`xqId` 学期 id（列表接口要传）、`call_over` 是否有点名考勤（1 显示）、
`imgUrl` 头像相对路径（拼 `<base>/image/` + imgUrl）。

## 请假列表

```
POST /leave/list
Body: jwt=<jwt>&xqId=<学期id>
      [&startdate=&enddate=&type=&state=]   筛选，可选
```

- 筛选：`type` 1=事假 2=病假（空=全部）；`state` 0=待审批 1=已撤销
  2=被驳回 3=已通过；`startdate/enddate` 为 datetime 字符串。
- 无分页参数，前端一次性渲染全部（`data` 为数组）。
- 列表项字段：`id`、`leave_type`（1 事假/其他 病假）、`examination_state`
  （见状态枚举）、`qjts` 请假时长（小时）、`gate_type`（1 出校门/2 不出）、
  `applyTime` 提交时间、`beginTime`/`endTime` 请假起止时间。

状态枚举 `examination_state`：`-1` 审批中、`0` 待审批、`1` 已撤销、
`2` 被驳回、`>=3` 已通过（详情页写死 3，列表页 >2 即已通过）。

## 请假详情

```
POST /leave/info
Body: jwt=<jwt>&id=<请假id>
```

`data` 字段：`tjr` 提交人、`examination_state`、`qjts`、`leave_type`、
`gate_type`、`phone` 联系方式、`beginTime`、`endTime`、`applyTime`、
`parentKnown`（1 是/2 否）、`parentPhone`、`leave_reason` 请假原因；
已通过时另有 `shy` 审批人、`shTime` 审批时间。

## 新建请假（只看代码，未提交）

```
POST /leave/save
Body: jwt=<jwt>
      &type=<1事假|2病假>
      &gateType=<1出校门|2不出>
      &phone=<联系方式>
      &startdate=<YYYY-MM-DD hh:mm:ss>
      &enddate=<YYYY-MM-DD hh:mm:ss>
      &parentKnown=<1是|2否>
      &parentPhone=<家长电话>
      &note=<请假原因, 最多150字>
```

- 全部必填；无附件上传、无审批人选择（审批流程服务端决定）。
- 成功 `code==200`，前端跳回请假列表。
- 注意原前端 bug：是否出校门的校验用了不存在的 `$("#gateType")`
  （元素是 class 不是 id），校验实际失效；App 端应正常校验。
- 再次提交：`/tz/AskForLeave?id=<原id>` 预填类型/时间/原因，
  提交仍走 `/leave/save`（不带 id，等于新建一条）。

## 撤销请假

```
POST /leave/revoke
Body: jwt=<jwt>&id=<请假id>
```

仅 `examination_state==0`（待审批）时详情页显示「撤销审核」。

## 销假

列表：`POST /eliminate/list`，参数同请假列表（jwt/xqId/筛选）。
列表项字段：`id`、`leave_type`、`examinationstate`（注意无下划线；
`null`=待销假、`0` 待审批、`1` 已撤销、`2` 被驳回、`3` 已通过）、
`xm` 姓名、`bjmc` 班级、`qjts`、`gate_type`、`applyTime`、
`beginTime`、`endTime`。

| 接口 | 参数 | 说明 |
|---|---|---|
| `POST /eliminate/dxjInfo` | jwt, id | 待销假详情（字段：tjr/qjts/leave_type/gate_type/kssj/jssj/applyTime/leave_reason） |
| `POST /eliminate/save` | jwt, qjid=<请假id> | 提交销假申请 |
| `POST /eliminate/Info` | jwt, id | 销假详情（字段：tjr/zt/qjlx/beginTime/endTime/tjTime/qjyy，zt==3 时 shy/shsj，含 xjid 销假id） |
| `POST /eliminate/revoke` | jwt, xjid=<销假id> | 撤销销假审核（zt==0 时） |
| `POST /eliminate/update` | jwt, xjid, qjid | 销假被驳回/已撤销后再次提交 |

销假状态 `zt`/`examinationstate`：0 待审批、1 已撤销、2 被驳回、3 已通过。

## 未实测项

- 列表/详情/销假接口的真实响应（探索时无 JWT；字段来自页面模板，可信度高，
  但类型如 qjts 是数字还是字符串、时间格式细节需 App 联调时确认）。
- `/tz/lesson` 课表接口（同平台有课表入口，可能一并解决课表接入）。
- 改密接口细节、JWT 过期时业务接口的错误码。

## 安全备注

- 平台 HTTP 明文 + IP 直连，App 需 ATS 例外；密码存 Keychain，不要照抄
  原站 localStorage 明文存密码的做法。
- JWT 有效期 2 小时，App 应在过期后用保存的凭据静默重新登录。
