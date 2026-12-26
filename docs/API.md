# QAPI3 API Reference

本文档覆盖仓库中 Controller 映射的全部 HTTP 端点，包括客户端接口、服务器节点接口和运维接口。

## 约定

- Base URL：`<server-root>`
- 默认请求和响应类型：`application/json`
- 时间戳：Unix 毫秒；个别历史接口也接受 Unix 秒。
- `Authorization` 支持 `Bearer <token>`；部分旧接口使用 `Token` 或 `token`。
- 用户令牌来自 `/qo/game/login`，有效期通常为 7 天。
- 节点令牌用于 Minecraft/代理/内部服务器接口，不等同于用户令牌。
- 以下标记：
  - **公开**：不需要认证或由业务自行校验。
  - **用户令牌**：`Authorization` 或 `token`。
  - **节点令牌**：`Token`、`Authorization` 或接口指定的节点认证方式。
  - **管理员/内部**：仅服务端、Webhook 或运维使用。

## 响应和错误

不同历史接口返回格式不完全一致，常见格式包括：

```json
{"code":0,"message":"ok"}
```

```json
{"result":true}
```

认证失败通常返回 HTTP `401`；参数错误通常返回 `400`；不存在资源通常返回 `404`。客户端应同时检查 HTTP 状态码和响应 JSON。

---

## 1. 健康检查和基础信息

| 方法 | 路径 | 认证 | 说明 |
|---|---|---|---|
| `GET` | `/` | 公开 | 返回 build、在线服务器数、SQL、Redis、代理数。 |
| `GET` | `/app/latest` | 公开 | 返回客户端版本和停服标志。 |
| `GET` | `/qo/time` | 公开 | 返回服务器当前 Unix 毫秒时间戳。 |
| `GET` | `/qo/alive/download` | 公开 | 查询主服务器存活状态，返回 `{"stat":...}`。 |
| `GET` | `/qo/download/status?id=<id>` | 公开 | 查询服务器状态（JSON），`id` 默认 `1`；若请求头带 `Accept: text/event-stream` 则自动升级为 SSE 实时流。 |
| `GET` | `/qo/download/status/stream?id=<id>` | 公开 | 服务器状态 SSE 实时流（Server-Sent Events），`id` 默认 `1`。连接即推当前快照，节点有状态上传时立即广播，并每 15 秒发送心跳注释（`: keep-alive`）。支持可选 `event=<name>`。 |
| `GET` | `/qo/stream/status?id=<id>` | 公开 | `/qo/download/status/stream` 的简短别名。 |
| `GET` | `/qo/download/stats` | 公开 | 返回 `stat.json` 统计数组。 |
| `GET` | `/qo/download/statpic` | 公开 | 返回 `image/png` 统计图。 |
| `GET` | `/attac` | 公开/内部 | 简单请求计数探针。 |

## 2. 账户、登录和玩家查询

### 登录和注册

| 方法 | 路径 | 认证 | 请求 |
|---|---|---|---|
| `POST` | `/qo/game/login` | 公开 | JSON：`username`、`password`、可选 `ip`、`web`、`clientId`。`clientId` 可为 `game` 或 `qcommunity`（`qmod` 与 `orin` 仅支持 CAS）；省略时按 `game` 记录。 |
| `POST` | `/qo/upload/registry` | 公开 | JSON：`name`、`uid`、`password`、`verificationMethod`、`verificationToken`。 |
| `POST` | `/qo/upload/confirmation` | 节点令牌 | JSON：`token`、`uid`、`task`；`task=0` 注册，`task=1` 修改密码。 |
| `POST` | `/qo/upload/password` | 公开 | JSON：`uid`、`password`。 |
| `POST` | `/qo/upload/loginattempt?auth=<auth>` | 内部 | 原始登录记录 JSON。 |
| `POST` | `/qo/upload/explevel?token=<token>&lvl=<lvl>&username=<name>` | 生存服节点 | 更新玩家经验等级。 |

登录成功示例：

```json
{"result":true,"token":"<login-token>","clientId":"game"}
```

### SSO 单点登录 (Auth Central / CAS)

QAPI3 提供基于 CAS 标准的单点登录服务，与中央登录页（`https://qoriginal.vip/login`）协同工作。QCommunity 保留 `/login` 门户，并通过 `/cas` 作为 CAS 客户端。Minecraft 插件端继续沿用传统的 `/qo/game/login` 账号密码体系。

| 方法 | 路径 | 认证 | 说明 |
|---|---|---|---|
| `POST` | `/qo/auth/ticket/grant` | 用户令牌 | 传入目标服务地址 `service`，签发一次性 Service Ticket（`ST-xxx`，有效期 3 分钟）。 |
| `POST` | `/qo/auth/serviceValidate` | 公开 | 客户端携带 `ticket` 与 `service` 换取专用的 QAPI 用户令牌与用户画像。 |
| `GET` | `/qo/auth/serviceValidate?ticket=<st>&service=<url>` | 公开 | GET 风格的 CAS 票据验证接口。 |
| `POST` | `/qo/auth/session/refresh` | 用户令牌 | 校验当前 token、滑动续期 7 天，并返回最新账号资料和 `clientId`。 |

#### 1. 申请票据 (`POST /qo/auth/ticket/grant`)
- Header: `Authorization: Bearer <user-token>`
- Body:
```json
{"service": "https://ai.qoriginal.vip/callback"}
```
- 响应成功 (200 OK):
```json
{
  "result": true,
  "ticket": "ST-xxxx",
  "redirectUrl": "https://ai.qoriginal.vip/callback?ticket=ST-xxxx",
  "expiresIn": 180
}
```

#### 2. 校验票据 (`POST /qo/auth/serviceValidate`)
- Body:
```json
{"ticket": "ST-xxxx", "service": "https://ai.qoriginal.vip/callback", "clientId": "qmod"}
```
- 响应成功 (200 OK):
```json
{
  "success": true,
  "user": "Glowingstone",
  "uid": 1294915648,
  "token": "...",
  "clientId": "qmod",
  "accountType": "qo",
  "attributes": {
    "score": 10,
    "frozen": false
  }
}
```

`clientId` 记录签发 token 的客户端来源，当前支持 `game`、`qcommunity`、`qmod`、`orin`。旧客户端未传时默认归类为 `game`；未知值返回 `INVALID_CLIENT_ID`。该标识用于来源区分，不作为授权凭据。

#### 3. 刷新会话 (`POST /qo/auth/session/refresh`)
- Header: `Authorization: Bearer <user-token>`，也兼容 `token` 请求头。
- 无需请求体。成功响应结构与票据校验相同，额外返回毫秒时间戳 `expiresAt`；保留原 token 和 `clientId`，将有效期续至当前时间后 7 天。
- 账号信息按当前绑定关系读取。过期、撤销或账号已删除的会话返回 `401 INVALID_TOKEN`；冻结账号（包括后来绑定到该账号的 QQ 游客会话）返回 `403 ACCOUNT_FROZEN` 并撤销该 token。

### 账户和卡片

| 方法 | 路径 | 认证 | 参数/请求体 |
|---|---|---|---|
| `GET` | `/qo/authorization/account` | 用户令牌 | 返回当前账户信息和该 token 的 `clientId`，可用于启动时刷新本地账户缓存。 |
| `GET` | `/qo/authorization/account/kotshi` | 用户令牌 | 返回 Kotshi 查询开关、共享额度、所有渠道的当日使用汇总和最近 20 条调用记录。 |
| `PATCH` | `/qo/authorization/account/kotshi` | 用户令牌 | JSON：`{"kotshi_query_enabled":true|false}`；更新是否允许 Kotshi 按玩家名查询当前账户资料。 |
| `POST` | `/qo/authorization/account/frozen?uid=<uid>` | 管理/内部 | 冻结账户。 |
| `GET` | `/qo/authorization/account/card?profileUuid=<uuid>` | 公开 | 查询指定玩家卡片。 |
| `POST` | `/qo/authorization/account/card/custom` | 用户令牌 | `Mapping.CardProfile` JSON。 |
| `GET` | `/qo/authorization/cards/obtained` | 用户令牌 | 当前用户已获得卡片。 |
| `GET` | `/qo/authorization/cards/info?id=<id>` | 公开 | 查询卡片详情。 |
| `GET` | `/qo/authorization/cards/all` | 公开 | 所有卡片。 |
| `GET` | `/qo/authorization/avatars/all` | 公开 | 所有头像。 |
| `GET` | `/qo/authorization/fortune` | 用户令牌 | 查询账户运势。 |
| `POST` | `/qo/authorization/auto-login` | 节点令牌 | JSON：`username`、`ip`；检查是否可自动登录。 |

### 玩家和注册信息

| 方法 | 路径 | 认证 | 参数 |
|---|---|---|---|
| `GET` | `/qo/download/registry?name=<name>` | 公开 | 按 Minecraft 用户名查询注册信息；`last_login` 为玩家最后上线的 Unix 毫秒时间戳，未记录时为 `0` 或 `null`。 |
| `GET` | `/qo/kotshi/player?name=<name>` | 公开 | Kotshi 专用玩家查询入口；按账户的 `kotshi_query_enabled` 设置决定是否返回资料，关闭时返回 `403`。 |
| `POST` | `/qo/player-statistics/upload` | 生存服节点 | 上传玩家累计统计快照：移动距离、伤害、击杀与鞘翅飞行时间。挖掘、放置直接复用排行榜累计数据。 |

`/qo/download/registry` 的响应包含 `statistics` 对象：`distance_cm`、`damage_dealt`（Minecraft 原始值，10 为 1 点伤害）、`mob_kills`、`blocks_mined`、`blocks_placed` 和 `elytra_flight_ticks`。
| `GET` | `/qo/download/name?qq=<qq>` | 公开 | 按 QQ UID 查询注册信息。 |
| `GET` | `/qo/download/avatar?name=<name>` | 公开 | 查询头像 URL；Minecraft 头像命中本地缓存时返回本服务图片地址。 |
| `GET` | `/qo/download/avatar/image?name=<name>` | 公开 | 读取本地缓存的 Minecraft PNG 头像；special 头像使用 `key=<cache-key>`。 |
| `GET` | `/qo/download/getgametime?username=<name>` | 公开 | 查询玩家累计游戏时间。 |
| `GET` | `/qo/download/logingreeting?username=<name>` | 公开 | 返回玩家时间和在线玩家列表。 |

### 关联账户

| 方法 | 路径 | 认证 | 参数/请求体 |
|---|---|---|---|
| `GET` | `/qo/authorization/affiliated/query` | 用户令牌 | 查询关联账户。 |
| `POST` | `/qo/authorization/affiliated/add` | 用户令牌 | 原始 JSON 关联账户数据。 |
| `DELETE` | `/qo/authorization/affiliated/remove?name=<name>` | 用户令牌 | 删除关联账户。 |

## 3. IP 白名单

| 方法 | 路径 | 认证 | 参数 |
|---|---|---|---|
| `GET` | `/qo/download/ip?ip=<ip>` | 公开 | 检查 IP 是否属于中国大陆。 |
| `GET` | `/qo/download/ip/whitelisted?ip=<ip>` | 公开 | 查询 IP 是否在白名单。 |
| `GET` | `/qo/authorization/ip/query` | 用户令牌 | 查询当前用户白名单。 |
| `GET` | `/qo/authorization/ip/add?ip=<ip>` | 用户令牌 | 添加 IP；每个用户最多 5 个。 |
| `DELETE` | `/qo/authorization/ip/remove?ip=<ip>` | 用户令牌 | 删除 IP。 |

IP 添加/删除常见返回码：`0` 成功，`1` 令牌无效，`2` 超出数量限制，`3` IP 不在白名单，`4` IP 格式无效。

## 4. 消息和留言

| 方法 | 路径 | 认证 | 说明 |
|---|---|---|---|
| `POST` | `/qo/msglist/upload` | 节点/消息源 | 上传消息并加入待持久化队列；正常关停时会清空队列。 |
| `GET` | `/qo/msglist/download` | 节点令牌 | 返回最近 300 条消息；重启后从数据库恢复，`Authorization` 中可使用 `Bearer`。 |
| `GET` | `/qo/msglist/public` | 公开 | 返回最近的公开消息，不包含系统消息（`from=2`）。 |
| `GET` | `/qo/webmsg/download` | 节点令牌 | 返回 Web 消息。 |
| `POST` | `/qo/authorization/message/upload` | 用户令牌 | 上传 Web 消息原始 JSON。 |
| `POST` | `/qo/leavemessage/upload?from=<from>&to=<to>&message=<message>` | 公开/业务校验 | 创建留言。 |
| `GET` | `/qo/leavemessage/get?receiver=<receiver>` | 节点令牌 | 查询接收者留言。 |

## 5. 排行榜、状态和游戏数据

### 排行榜

| 方法 | 路径 | 认证 | 说明 |
|---|---|---|---|
| `GET` | `/qo/rankings?limit=<n>` | 公开 | 新版综合排行榜，`limit` 默认 50，最大 100。 |
| `GET` | `/qo/destroy/download` | 公开 | 挖掘排行榜。 |
| `GET` | `/qo/place/download` | 公开 | 放置排行榜。 |
| `GET` | `/qo/playtime/download` | 公开 | 在线时长排行榜。 |
| `POST` | `/qo/destroy/upload` | 节点令牌 | 上传挖掘统计。 |
| `POST` | `/qo/place/upload` | 节点令牌 | 上传放置统计。 |

综合排行榜示例：

```json
{
  "generatedAt": 1700000000000,
  "rankings": {
    "destroy": [{"rank":1,"name":"Steve","value":1200,"unit":"blocks"}],
    "place": [{"rank":1,"name":"Alex","value":900,"unit":"blocks"}],
    "playtime": [{"rank":1,"name":"Steve","value":3600,"unit":"minutes"}]
  }
}
```

### Minecraft 服务器上报

| 方法 | 路径 | 认证 | 说明 |
|---|---|---|---|
| `POST` | `/qo/alive/upload` | 节点令牌 | JSON：`timestamp`、`stat`；上报存活状态。 |
| `POST` | `/qo/upload/status` | 节点令牌 | 上传服务器状态原始 JSON。 |
| `POST` | `/qo/online?name=<name>&ip=<ip>` | 节点令牌 | 玩家上线，`ip` 可省略。 |
| `POST` | `/qo/offline?name=<name>` | 节点令牌 | 玩家下线。 |
| `POST` | `/qo/upload/gametimerecord?name=<name>&time=<minutes>` | 节点令牌 | 上报游戏时间。 |

## 6. 地铁和交通

### 地铁旧接口

| 方法 | 路径 | 认证 | 说明 |
|---|---|---|---|
| `GET` | `/qo/metro/download` | 公开 | 下载地铁 JSON。 |
| `POST` | `/qo/metro/upload` | 节点令牌 | 上传地铁原始 JSON。 |

### 交通查询接口

| 方法 | 路径 | 参数 |
|---|---|---|
| `GET` | `/qo/transportation/station/id?id=<id>` | 按站点 ID 查询。 |
| `GET` | `/qo/transportation/station/all` | 查询所有站点。 |
| `GET` | `/qo/transportation/station/name?name=<name>` | 按名称查询站点。 |
| `GET` | `/qo/transportation/line/id?id=<id>` | 查询线路站点。 |
| `GET` | `/qo/transportation/line/detail?id=<id>` | 查询线路详情。 |
| `GET` | `/qo/transportation/line/name?name=<name>` | 按名称查询线路。 |
| `GET` | `/qo/transportation/dimension/all` | 查询所有维度枚举。 |
| `POST` | `/qo/transportation/calculate` | 计算路线，见下方 JSON。 |

路线请求：

```json
{
  "start": "station-id-or-name",
  "end": "station-id-or-name",
  "banned_dims": ["NETHER"],
  "banned_types": ["WALK"],
  "exclude_dims": [],
  "exclude_types": []
}
```

`banned_*` 和 `exclude_*` 会合并。维度常用值为 `OVERWORLD`、`NETHER`、`THE_END`；交通类型由服务端 `LineType` 枚举定义。

## 7. 注册验证

| 方法 | 路径 | 认证 | 说明 |
|---|---|---|---|
| `GET` | `/qo/registration/verification-methods` | 公开 | 查询可用注册验证方式。 |
| `POST` | `/qo/registration/quiz/session` | 公开 | JSON：`name`、`uid`；创建答题会话。 |
| `POST` | `/qo/registration/quiz/submit` | 公开 | JSON：`sessionId`、`name`、`uid`、`answers`；提交答题。 |
| `POST` | `/qo/registration/minecraft/session` | 公开 | JSON：`name`、`uid`；创建 Minecraft 测试会话。 |
| `POST` | `/qo/registration/minecraft/claim` | Chamber 节点 | JSON：`name`；领取测试会话。 |
| `POST` | `/qo/registration/minecraft/status` | 公开 | JSON：`sessionId`、`name`、`uid`；查询测试状态。 |
| `POST` | `/qo/registration/minecraft/result` | Chamber 节点 | JSON：`sessionId`、`name`、`passed`；提交测试结果。 |

## 8. 交通扩展、武器和库存

### 精英武器

| 方法 | 路径 | 认证 | 参数 |
|---|---|---|---|
| `GET` | `/qo/elite/download?username=<username>` | 公开 | 查询用户武器。 |
| `POST` | `/qo/elite/create?owner=<owner>&type=<type>&description=<description>&name=<name>` | 节点令牌 | 创建武器。 |
| `POST` | `/qo/elite/batch?requester=<requester>&uuid=<uuid>&damage=<n>&kills=<n>` | 节点令牌 | 批量增加伤害/击杀统计。 |
| `GET` | `/qo/elite/query?uuid=<uuid>` | 公开 | 按 UUID 查询武器。 |

### 背包查看请求

| 方法 | 路径 | 认证 | 参数 |
|---|---|---|---|
| `GET`/`POST` | `/qo/inventory/request?name=<owner>&from=<viewer>` | 生存服节点 | 创建查看背包请求。 |
| `GET` | `/qo/inventory/query?secrets=<secret>` | 生存服节点 | 查询请求是否批准。 |
| `POST` | `/qo/inventory/consume?secret=<secret>` | 生存服节点 | 消费已批准请求。 |
| `GET`/`POST` | `/qo/inventory/validate?secret=<secret>` | FULL 权限 | 批准背包查看请求；也接受 `key` 或 `auth`。 |

### 飞行、战区和代理

| 方法 | 路径 | 认证 | 说明 |
|---|---|---|---|
| `POST` | `/qo/flight/upload` | 生存服节点 | 上传飞行记录。Header：`auth`。 |
| `GET` | `/qo/flight/download` | 公开 | 查询活动飞行记录。 |
| `GET` | `/qo/combatzone/download` | 公开 | 下载战区数据。 |
| `POST` | `/qo/combatzone/upload` | 生存服节点 | Body 为战区原始数据，参数 `token`。 |
| `POST` | `/qo/proxies/accept` | 代理 | Body 为代理心跳令牌。 |
| `GET` | `/qo/proxies/status` | 公开/内部 | 查询代理状态。 |
| `GET` | `/qo/proxies/query?token=<token>` | 公开/内部 | 查询代理名称。 |
| `POST` | `/kuma/upload` | Kuma 内部 | 上传 Kuma 监控消息。 |

## 9. Advancement 和 Fallen 活动

### Advancement

| 方法 | 路径 | 认证 | 请求 |
|---|---|---|---|
| `POST` | `/qo/advancement/upload` | QO 节点 | Header `Token`；JSON：`player`、`advancement`。 |
| `GET` | `/qo/advancement/all` | 公开 | 所有 advancement。 |
| `GET` | `/qo/advancement/completed?name=<name>` | 公开 | 玩家已完成 advancement。 |

### Fallen 阵营

| 方法 | 路径 | 认证 | 请求 |
|---|---|---|---|
| `GET` | `/qo/authorization/fallen/team` | 用户令牌 | 查询当前用户阵营。 |
| `POST` | `/qo/authorization/fallen/team` | 用户令牌 | Body 为阵营选择数据；只能选择一次。 |
| `GET` | `/qo/fallen/team?username=<name>` | QO 节点 | 查询指定玩家阵营。 |
| `GET` | `/qo/fallen/status` | 公开 | 查询活动状态。 |
| `POST` | `/qo/fallen/status` | 生存服节点 | Body 为活动状态快照。 |

## 10. LLM API

### 认证

- 用户聊天接口：用户登录令牌。
- Bot 接口：节点令牌。
- 推荐 Header：`Authorization: Bearer <token>`。
- 兼容旧 Header：`token: <token>`。

### Weekly Limits 与 Paid Credits

Web、QQ Bot 和 Minecraft 在认证后归一到同一个 QQ UID，共享 Weekly Units 与永久 Paid Credits。按默认个人额度比例 80%，QQ 访客每周 128 Units、最多 5 个并发请求；正式 QO 账户每周 192 Units、最多 10 个并发请求。注册提升同一身份的上限，保留本周已用额度。每周一北京时间 00:00 切换周账本，无定时扫描、不累积。

- Kotshi 普通聊天默认发送 `model: "auto"`，由 QAPI3 根据当前请求和对话上下文选择 `fast` 或 `thinking`。Builder 可以显式选择 `fast` 或 `thinking`。body 的 `model` 字段生效，query 参数仍可覆盖 body。provider、model_id、推理策略与计价均由服务端配置。
- 模型按各自的 `reasoning.defaultEffort` 与 `reasoning.maxEffort` 控制推理强度。网页入口可请求推理强度；Fast 默认关闭推理，Thinking 默认 medium 且最高为 high。QQ Bot 始终由服务端强制关闭推理。
- `GET /qo/asking/v1/quota` 返回 `limit`、`used`、`remaining`、Unix 秒 `reset_at`、`paid_credits`、`period: weekly`。
- `X-Request-ID` 在同一 QQ 身份的所有入口之间防重复，即使跨周也不能重用。
- 请求按照配置的人民币计价预留；获得所有工具轮次的真实 Usage 后，按 `max(1, ceil(actualCostCny / 0.005))` 结算。优先 Weekly，不足部分使用 Paid Credits，同一请求可跨池扣费。
- 成功响应包含 `quota`，其中 `charged_units` 表示本次实际消耗。流式结算事件在 `[DONE]` 前发送。流式响应头是预留时的快照，最终余额以结算事件或额度查询为准。
- HTTP 429 `quota_5h_exceeded` 表示访客的 5 小时额度不足；可按 `Retry-After` 秒数等待，或用同一 QQ [注册正式 QO 账号](https://qoriginal.vip/register) 解除短窗限制。`weekly_quota_exceeded` 表示周额度及可用补充余额不足；`rate_limited` 表示并发限制。数据库不可用返回 503，阻止未记账的调用。
- 请求失败、流提前结束、客户端取消会退款。成功后缺失真实 Usage 或结算失败，预留转为 `pending`，保留余额并等待对账。
- `GET /qo/authorization/account/kotshi` 提供账户额度（每周免费余额与独立 `paid_credits`）、所有渠道的今日汇总和最近 20 条调用记录（不限今日）。记录返回 `source`、状态、token 用量和时间，不返回具体 `model` 或 `mode`；查询仅限当前登录用户。玩家资料的隐私开关与原接口保持兼容。

个人周额度按 `qapi.llm.personal-weekly-percent`（默认 80）乘以配置的基数：正式账号 `qapi.llm.weekly-limit`（240）、访客 `qapi.llm.guest-weekly-limit`（160）。期间活动倍率也参与有效周额度的计算。访客五小时限额默认开启（`qapi.llm.guest-five-hour.enabled=true`）。同一 QQ 首次成功扣额时开启五小时固定窗口；过期后，下次成功扣额会开启新窗口。访客上限取本人有效周额度的 20%，四舍五入到整 Units（默认 26）。额度查询、账户设置和结算结果的原有周字段保持原义，并在 quota 对象内返回：
- 访客：`"quota_5h":{"exempt":false,"limit":26,"used":0,"remaining":26,"reset_at":null}`；开始后 `reset_at` 为 Unix 秒。
- 正式 QO：`"quota_5h":{"exempt":true}`。开关关闭时省略该对象。

计量适用于本人的对话和生图，包括由群共享池或 Paid Credits 支付的部分。已受理对话按真实用量完成结算；超出本窗口后暂停新请求。周额度的响应头仍为周值；429 的 `Retry-After` 对应实际拒绝原因。部署与回滚顺序见 [AI 配额配置](AI_BILLING.md)。

圣诞限时活动由 `qapi.llm.promotion.multiplier`、`qapi.llm.promotion.starts-at` 和带偏移的 `qapi.llm.promotion.ends-at` 控制，默认于 2026-12-25 00:00:00 开始，并持续到 2027-01-03 23:59:59（UTC+8，起止均含）。活动期间注册用户每周 384 Units、访客每周 256 Units，启用的试点群组共享额度上限也同步翻倍；到期后自动恢复常规上限，不重置已用额度。活动只提高免费额度，不改变 Paid Credits 或实际用量扣费。数据库表自动按需创建，旧 Redis 每日计数不迁移为 Paid Credits。模型缺失计价返回 503 `pricing_unavailable`，数据库扣额失败返回 503 `quota_unavailable`。

爱发电：

- `POST /qo/asking/v1/credits/purchase`：Bearer 登录令牌，body `{"amount":5}`、`10` 或 `20`。分别获得 350、800、1800 Credits。服务端创建购买意向，返回 `purchase_intent`、`checkout_url`、`credits`。
- `POST /hooks/afdian`：固定公开回调端点。先对 `data.sign` 做 RSA/SHA256 验签，再通过 `query-order` 查询官方订单；实际 SKU、数量、金额、成功状态、`custom_order_id` 全部以查询结果为准。
- 连通性通知和普通赞助回调直接确认收达，不充值。已验签但官方暂时查不到的商品订单持久化到 `ai_afdian_pending_order` 后返回 `ec:200`，后台重试核验；持久化失败仍返回 503。查不到订单不会发放 Credits。
- `POST /qo/asking/v1/credits/reconcile`：Bearer 登录令牌，重试本人的已知 Usage 待结算记录，返回 `settled` 数量。Usage 缺失和进程崩溃留下的预留需要运营核对，不自动猜测收费或退款。
- `UNIQUE(provider,out_trade_no)` 与 `UNIQUE(intent_id)` 确保重复通知、重复订单和一个购买意向的多次支付不会重复充值。

完整配置及预算说明见 [AI billing](AI_BILLING.md)。

### OpenAI Chat Completions

`POST /qo/asking/v1/chat/completions`

兼容 OpenAI Chat Completions 请求。常用字段：

```json
{
  "model": "fast",
  "stream": false,
  "enable-markdown": false,
  "reasoning_effort": "none",
  "messages": [
    {"role": "user", "content": "你好"}
  ]
}
```

模型别名：

- `auto`（Web/Kotshi 普通聊天）：按用户和 `conversation_id` 复用首次成功的 Decisions API 档位。只发送最近一条用户消息的文本（最多 512 个 Unicode 码点，超长时保留开头 320 和结尾 191，中间加省略号），图片和结构化附件仅发送类型标记。后续轮次即使切换话题也沿用该档位，不按关键词判断。无会话 ID 时仅复用 10 分钟内完全相同的请求体。并发共享决策，单进程最多保留 4096 条，淘汰、重启或配置重载后重新判断。主模型上下文和额度结算不变。未配置 Decisions API、请求失败或答案无效时回退到 `fast`。Bot 入口只接受显式档位。
- `fast`
- `thinking`

`stream=false` 返回 JSON；`stream=true` 返回 SSE。`fast` 与 `thinking` 通过 `working.<mode>.provider` 和 `working.<mode>.model_id` 解析模型，provider 的 `models.<model_id>.protocol` 选择 `responses`、`chat-completions`、`anthropic` 或 `google`（兼容 `gemini`）。客户端只能发送 `auto`、`fast` 或 `thinking`，不能用上游模型名请求路由。Responses 路径把 `reasoning_effort` 转为 `reasoning.effort`；Anthropic 路径按模型 `thinkingMode` 转为 thinking budget 或 `output_config.effort`；Google 路径在 Gemini 3+ 模型上按档位映射为 `thinkingLevel`（`MINIMAL`/`LOW`/`MEDIUM`/`HIGH`），在 Gemini 2.5 模型上映射为 `thinkingBudget`，并保持对外 Chat Completion 格式。所有协议的交互请求均支持启用上游 Web Search；Google 协议支持内置 `googleSearch` 与函数工具混用，并将 `groundingChunks` 来源链接自动拼接到回复末尾；Anthropic 支持 `pause_turn` 续接、搜索与本地工具混用，并返回来源链接。上游需要支持对应搜索功能且账户已启用；Anthropic 搜索失败会返回错误，不会悄悄移除搜索继续请求。工具调用、群上下文、记忆、历史检索和 RAG 在各协议中均可用；工具轮次会完整回传上游 output item，以保留模型需要的 reasoning 上下文。

`reasoning_effort` 支持 `none`、`low`、`medium`、`high`、`xhigh`、`max`，也可传 Responses 形式的 `{"reasoning":{"effort":"high"}}`，两者不可同时出现。所选模型的 `reasoning.defaultEffort` 决定客户端未传值时的默认强度，`reasoning.maxEffort` 为网页请求设置上限。`max` 请求最高按配置上限处理。QQ Bot 入口始终关闭思考。

流式 SSE 会先发送若干 `data:` JSON 状态帧（`object: "kotshi.status"`），例如
`{"phase":"analyzing","label":"正在分析问题…"}`、
`{"phase":"query","label":"正在查询玩家资料…"}` 或
`{"phase":"web_search","label":"正在进行 Web 搜索…"}`。状态帧只包含高层阶段与固定文案，
不包含工具参数或隐藏思维内容；客户端应忽略无法识别的状态帧并继续处理标准 Chat Completions delta。

`enable-markdown` 为可选布尔值，缺省或 `false` 时保持现有纯文本输出规则；设置为 `true` 时允许模型使用标准 Markdown。该字段只控制输出提示，不会透传给上游 provider。

Web 流式请求会校验 `Origin`，允许来源由 `qapi.llm.web-allowed-origin-patterns` 配置；默认允许 `https://qoriginal.vip`、`https://*.qoriginal.vip` 和本地开发端口。SSE 响应包含 `X-Accel-Buffering: no` 与 `Cache-Control: no-cache, no-transform`，部署反向代理时必须保持流式转发且不得缓冲。

### Builder 客户端原生工具

Web Chat 可设置 `tool_execution:"client"`，同时提交 `tools`（OpenAI function JSON Schema）与 `tool_choice:"auto"|"none"`。客户端工具名称不由 QAPI 的服务端工具白名单判定；QAPI 只校验 function 定义格式、重复名称、最多 64 个定义和 32 KiB 请求大小，然后原样转发。此模式通过独立的单轮上游转发路径运行，**不调用服务端工具执行器**，不注入搜索工具；所有编辑、填充、截图及 IndexedDB 保存均由 Web 客户端决定是否执行。

响应保留标准 `message.tool_calls` 的调用 ID、函数名和参数。SSE 先发送状态，待上游完整完成后发送 completion JSON，再发送额度及 `[DONE]`。浏览器仅在完整成功后执行，并在下一请求中提交配对的 `assistant.tool_calls` 与 `role:"tool",tool_call_id,content`。工具结果 `content` 为 JSON 字符串；图片用随后带调用 ID 的 `user` 多模态消息携带，兼容各上游协议。服务端校验调用/结果配对，超大上下文直接拒绝，不拆散工具链。

每个请求只做一轮模型推理，客户端负责自动续接及上限，沿用正常计费和限流。为避免向浏览器泄露或依赖签名思维，客户端工具模式的 Anthropic 路径关闭 extended thinking，名为 DeepSeek 的 Chat Completions provider 关闭 thinking；Google 路径在无状态历史续接时自动注入 `skip_thought_signature_validator` 哨兵签名（并保留不超过 `medium` 的单步推理预算），且将 `tool_choice="none"` 映射为 `functionCallingConfig.mode="NONE"`。普通聊天的工具和思考流程不受影响。需要与 Kotshi 对应版本一起部署。

### Bot 对话

`POST /qo/asking/v1/chat/completions/bot`

必需 Header：

- `X-QQ-UID: <qquid>`（跨 QQ、Kotshi Web 与已绑定 Minecraft 身份的唯一用户标识）
- 可选 `X-QQ-Group-ID: <group-id>`
- 可选 `X-QQ-Name: <name>`
- 节点认证：`Authorization` 或 `token`

Body 与 Chat Completions 相同。QQ Bot 固定使用 `none`，不能由用户请求开启思考。

可选请求字段 `qbot_message_source_id` 和 `qbot_reply_source_id` 对应当前消息与被引用消息在归档中的 `sourceId`，仅用于 Bot 群聊。服务端据此排除当前消息，并优先附上同群的引用及相邻消息。

### Minecraft 对话

`POST /qo/asking/v1/chat/completions/minecraft`

必需 Header：

- `X-Minecraft-Name`
- 节点认证：`Authorization` 或 `token`

旧版插件可选传 `X-Minecraft-Coordinate` 和 `X-Minecraft-HP`。新版插件按需查询现场，回复仅发给本人，历史按 `minecraft:<uid>` 保存，不再映射 QQ 群。

Minecraft 请求遵循 Fast / Thinking 档位策略，显式 high/max 参数可提升到 high。

### Minecraft 本人现场查询

仅标准 `SERVER` 节点 1、4 使用 `Authorization` 节点令牌。QAPI 在内存中按请求 ID 和节点匹配，轮询和工具调用需到达同一进程。先更新 QAPI，再重启插件宿主。

- `POST /qo/asking/v1/world/poll` 发送 `{}`，最多等待 20 秒，返回 `{"id":"…","name":"Steve","scope":"scene"}` 或空响应体。
- `POST /qo/asking/v1/world/results` 发送 `{"id":"…","scene":{"food":18}}`。玩家不在线或不可查询时省略 `scene`。超时、重复或错服返回 404。
- `observe_my_world` 可选 `scope`，默认 `scene`，含准星目标方块状态、光照与受电强度。`inventory` 只返回采集时间和按材料名汇总的主背包及快捷栏数量（如 `scene.inventory.STONE`），不含副手、装备、自定义名、物品元数据或容器内部。旧插件返回的普通现场不能用于背包查询。工具按登录 UID 查本人主账号。QQ 私聊、Kotshi 普通对话、游戏内可调用。QQ 群禁用。等待上限 5 秒，最多 64 个并发请求，同一玩家最多一个。结果反映执行时的状态，未加载区块附近可能省略目标和生物。现场不进入服况广播，生成的回复仍按私聊历史规则保存。
- 下列无参数工具沿用上述私聊权限和在线检查。QAPI3 根据工具名固定 poll 的 `scope`，不接受模型指定玩家或节点。插件返回 `scene.captured_at_ms` 和 `scene[scope]`，不返回坐标、物品自定义名、容器内容或玩家身份。旧版插件不支持时返回不可用。
  - `get_my_equipment` 对应 `equipment`，按主副手和护甲槽位返回物品类型、附魔等级及适用的耐久信息，空槽省略。
  - `get_my_condition` 对应 `condition`，含生命、吸收生命、饥饿、饱和度、氧气、着火时间、经验等级和效果。时间单位为游戏刻，效果持续时间 -1 表示无限。
  - `inspect_my_target_mob` 对应 `target_mob`，含准星六格内可见非玩家生物的类型、生命和距离。无可查目标时 `found=false`。
  - `get_my_hotbar` 对应 `hotbar`。`selected` 为选中格号（1 到 9），`slots` 仅含非空格的 `slot`、`type` 和 `count`，不读副手或其余背包。
  - `inspect_my_target_block` 对应 `target_block`。检查六格内的准星方块，未命中返回 `found=false`，周围区块未加载时不可用。命中时包含 `target_state`、总光照 `target_light`、天空光 `target_sky_light`、方块光 `target_block_light`、主手 `main_hand`、掉落是否需要正确工具 `requires_correct_tool`、主手是否适用 `preferred_tool`。相邻区块均已加载时还包含受电强度 `target_power`。工具适用性不保证实际掉落。
  - `get_my_connection` 对应 `connection`。返回本人延迟 `ping_ms`、客户端视距 `client_view_chunks`、服务端视距 `view_chunks`、模拟距离 `simulation_chunks`（距离单位均为区块），以及有有效采样时的当前服平均每刻耗时 `mspt` 和一分钟 `tps_1m`。不包含网络地址或其他玩家信息，不能据此判断客户端帧率。

### 历史消息归档

`POST /qo/asking/v1/chat/history`

必需 Header：

- `X-QQ-Group-ID`
- 节点认证：`Authorization` 或 `token`

Body：

```json
{
  "messages": [
    {
      "sourceId": "message-id",
      "qquid": 123,
      "name": "player",
      "content": "消息内容",
      "time": 1700000000000
    }
  ]
}
```

旧 qbot 可以传 `uid`，新客户端应发送 `qquid`。历史消息供对话按需检索。自动提取成员画像默认关闭，可通过 `LLM_PERIODIC_MEMBER_PROFILES_ENABLED=true` 单独启用。

群聊请求不按提问用词决定是否附加摘要。`LLM_GROUP_SUMMARY_ENABLED=true`（默认）时，已有且符合隔离策略的本群事实摘要以最多 240 个估算 token 放入 `group_history.facts`，仅供参考。没有摘要时不触发生成，私聊不附加群摘要。近期消息和引用仍受上下文预算限制。以下按日期生成的管理员群摘要是独立功能。

### 按需生成群摘要

`POST /qo/asking/v1/chat/history/summary?period=today`

- 接受 Bot 节点令牌，要求正数 `X-QQ-Group-ID` 和 `X-QQ-UID`。
- `X-QQ-UID` 必须在 provider 配置的 `adminUids` 中。官方 QQ 模式使用 qbot 派生的内部 `qquid`。未列入名单的用户收到 `403 admin_required`，读取缓存摘要同样需要该权限。
- `period` 支持 `today` 和 `yesterday`，按北京时间计算，默认 `today`。
- 成功返回 `date`、`summary`、`messages_used`、`partial` 和 `cached`。对话较多时最多采用最近 200 条且受输入预算限制，此时 `partial` 表示只覆盖部分记录。当天没有归档时 `messages_used` 为 0。
- 同群、同日期的结果在进程内共享。生成后五分钟内复用已缓存的结果，之后只在相关归档更新时重新生成。模型用量按 `on-demand-group-summary` 记入系统用量。


### 旧版 SSE

`POST /qo/asking/ask`

- 用户令牌：`Authorization` 或 `token`
- Query：可选 `model=fast|thinking`
- Body：原始文本 prompt
- 响应：`text/event-stream`
- 完成事件：`[DONE]`

### LLM 内置工具

普通对话由模型根据当前可用的工具定义和上下文决定是否调用工具，不要求固定的调用前应答。Web 和 QQ 私聊均注入本人游戏现场的访问边界，实际权限仍由服务端校验。Builder 客户端工具模式不注入服务端工具。Responses 路径的非流式与 SSE 请求支持以下内置工具：

- `observe_my_world`
- `get_my_equipment`
- `get_my_condition`
- `inspect_my_target_mob`
- `get_my_hotbar`
- `inspect_my_target_block`
- `get_my_connection`
- `get_server_status` 仅返回概览及在线名称，移除玩家坐标和血量。
- `get_current_date`：查询当前日期和时间，可选传入 IANA 时区，默认使用 `Asia/Shanghai`。
- `get_player_rankings`
- `query_metro_lines`
- `search_minecraft_knowledge`
- `search_chat_history`：按当前群、成员和时间范围检索。多个关键词用空格分隔，结果可附上命中的上下文消息。
- `add_memory`：由模型选择是否写入明确事实，必传 `subject`、`memory_key`、`fact` 和 `tier`（`core`、`episodic` 或 `semantic`）。可指定 `scope`、`importance` 和 `expires_in_days`。`episodic` 默认 14 天过期。记忆和画像写入工具拒绝疑似凭据、联系方式、证件号码及链接。
- `search_memory`
- `forget_memory`
- `get_member_profile`
- `upsert_member_profile`
- `forget_member_profile_field`
- `get_remain_balance`：查询当前 LLM API 账户的 token 余额。
- `generate_image`：仅向 QQ 会话提供，Web、Minecraft 和来源不明的请求不提供该工具。
- `get_user_quota`：查询当前用户的每周 Units、Paid Credits、每周上限、重置时间及账户类型（QO 绑定用户/游客），若为游客还会附带加入 QO 获取更多额度的提示。
- `set_msg_emoji_like`：为群消息设置表情回应（贴一贴）。`emoji_id` 支持语义名或数字 ID，当前支持 `monkey_head`（128053，🐵）与 `laugh_8`（521，狂笑之八，用于嘲笑、附和等场景）。需配置 `QBOT_ENDPOINT` 与 `QBOT_TOKEN` 指向 qbot。

qbot 从进程工作目录的 `permissions.json` 读取逐群权限。按目标群分别授予 `action_text`、`action_image` 与 `reaction` 才能使用对应受信接口；未获授权的群调用返回 HTTP `403`。

### LLM 配置

`imageGeneration` 单独配置图片生成端点、token、模型、尺寸和质量。`complexity` 是可选的服务端配置，省略时出站请求不包含此字段；对话模型的工具参数不会启用或覆盖它。使用第三方转发端点时，应先确认该端点实际支持此参数再配置。

图片端点返回非 2xx 时，`data/llm/toolcall-failure.log` 会记录 `stage=image_generation`、图片模型、端点、实际发送的尺寸/质量/复杂度、HTTP 状态、上游 request ID（若响应头包含）和错误响应；此诊断不包含请求提示词、认证头或端点的查询参数。借此可以区分图片端点失败与主对话模型在工具调用前的失败。

provider 配置文件默认为 `data/llm/providers.json`，可由 `LLM_PROVIDERS_FILE` 覆盖。`LLM_PROVIDER` 选择默认 provider，用于默认上下文、压缩设置和图片生成设置。工作模型由根级 `working` 单独绑定。配置结构示例见 [providers-priced.json](examples/providers-priced.json)。

- `chatCompletionsUrl`
- `responsesUrl`
- `anthropicUrl`（兼容拼写 `antrophicUrl`）
- `googleUrl`（可选，未配置时默认 `unavailable`，当模型协议选用 `google` / `gemini` 时生效）
- `token` 或 `tokenFile`
- `contextWindow`
- `models.<model_id>.model`（发往上游的模型名）
- `models.<model_id>.conversationStyle`（可选字符串，例如 `"使用自然口语，简短回应。"`）。仅为这个模型配置追加对话风格；省略或留空则不追加，不根据模型名称推断。故障切换时采用备用模型自己的配置，不继承主模型风格。
- `models.<model_id>.protocol`（`responses` / `chat-completions` / `anthropic` / `google`，无默认值；兼容 `antrophic`、`gemini`）
- `models.<model_id>.pricing`（该模型的计价）
- `models.<model_id>.reasoning.defaultEffort` 与 `models.<model_id>.reasoning.maxEffort`（可选值为 `none`、`low`、`medium`、`high`、`max`）
- `models.<model_id>.thinkingMode`（Anthropic / Google 可选：`enabled` / `adaptive` / `disabled`，默认 `enabled`）
- `balanceUrl`（可选）
- `compact.enabled`
- `compact.triggerTurns`
- `compact.triggerPercent`
- `compact.keepTurns`
- `compact.maxSummaryChars`

顶层 `working.fast` 和 `working.thinking` 各含 `provider` 与 `model_id`，引用 `providers.<provider>.models.<model_id>`。model_id 同时确定协议、推理配置与计价，因此同一 mode 可以路由到不同 provider。

顶层 `summary` 独立配置摘要模型，字段为 `provider`、`model_id` 和可选 `contextWindow`。其 provider 与模型必须已在 `providers` 中声明，计价从对应的 `models.<model_id>.pricing` 读取。未配置顶层 `summary` 时，系统使用 `working.fast` 模型作为摘要模型。

顶层 `decision` 配置 Decisions API 的 `endpointUrl`、`model`、`token` 或 `tokenFile`、`timeoutSeconds`。默认 endpoint 为 `https://api.openai.com/v1/decisions`。`model` 必须填写，QAPI3 会将其原样发送给 endpoint，支持网关自定义模型名。Decision 调用作为服务端路由开销，不计入用户模型额度。决策失败、拒答或返回无效档位时回退到 `fast`。

会话历史自动压缩由默认 provider 的 `compact` 对象控制：超过 `compact.triggerTurns`
（默认 `12`）或估算 token 达到 `compact.triggerPercent`（默认主窗口的 `70%`）时，较早轮次会使用
`summary.model_id` 生成滚动摘要，保留最新 `compact.keepTurns`（默认 `4`）轮原文。设置
`compact.enabled=false` 可关闭。

三个端点均按 JSON 原值使用，不会相互推导。不可用端点填写字符串 `"unavaliable"`（也接受 `"unavailable"`）；缺少端点或模型选择不可用端点均视为非法配置。旧的字符串模型配置和 `responsesModels` 必须迁移为模型对象。旧版根级 `routes` 与 provider 内部 `summary` 仅为迁移期兼容格式，建议改用 `working` 与顶层 `summary`。配置加载时校验所有 provider 和 working 引用；非法热更新保留上一个有效快照。

`summary.model_id` 必须精确引用对应 provider 中已声明的 model_id，不接受上游模型名反查。摘要和会话压缩不启用联网搜索或本地工具。

## 11. GitHub Webhook

`POST /hooks/accept`

- Header：`X-Hub-Signature-256: sha256=<hmac>`
- Body：GitHub webhook 原始 JSON
- Secret：`GITHUB_WEBHOOK_SECRET` 或 `qapi.github.webhook-secret`
- 成功：HTTP `204`
- Secret 未配置：HTTP `503`
- 签名错误：HTTP `401`

## 12. 其他内部端点

| 方法 | 路径 | 说明 |
|---|---|---|
| `POST` | `/qo/upload/status` | 节点状态上报。 |
| `POST` | `/qo/upload/loginattempt` | 登录日志上报。 |
| `POST` | `/qo/upload/explevel` | 经验等级更新。 |
| `POST` | `/qo/upload/gametimerecord` | 游戏时间上报。 |
| `POST` | `/qo/online` | 玩家上线事件。 |
| `POST` | `/qo/offline` | 玩家下线事件。 |
| `POST` | `/qo/msglist/upload` | 消息节点上报。 |
| `POST` | `/qo/metro/upload` | 地铁数据上传。 |
| `POST` | `/qo/advancement/upload` | Advancement 上报。 |
| `POST` | `/qo/flight/upload` | 飞行记录上报。 |
| `POST` | `/hooks/accept` | GitHub webhook。 |

`/error` 为 Spring/WebFlux 错误处理入口，不建议客户端直接调用。

---

## 13. 赛季成长与生涯经验

Thulium 提供挖掘速度（`mining`）、移动与攻击速度（`combat`）、矿物产出（`ore`）三个赛季加成。每 250 XP 升一级，25,000 XP 时达到 Lv.100。每年 1 月、5 月、9 月 1 日北京时间零点开始新赛季。生涯经验跨服共享，每 500 XP 升一级，随玩家长期累计。

| 方法 | 路径 | 认证 | 说明 |
|---|---|---|---|
| `GET` | `/qo/thulium/growth/v2/player?name=<player>` | 公开 | 当前赛季的三个 `tracks` 与独立的 `career`。四个进度对象都提供累计 XP（`seasonXp`）、等级、本级起点和下一级起点。 |
| `GET` | `/qo/thulium/growth/v2/me` | 用户令牌 | 查询当前账号的进度。 |
| `GET` | `/qo/thulium/growth/v2/leaderboard?track=<track>&limit=<n>` | 公开 | 支持 `overall`（三条赛季经验总和）、`mining`、`combat`、`ore`、`career`，最多 50 条。 |
| `POST` | `/qo/thulium/growth/v2/node/sync` | 节点令牌 | 槽位 5 提交 `username`、`batchId`（UUID）、`seasonId`、`miningDelta`、`combatDelta`、`oreDelta`、`careerDelta`。其中 `careerDelta` 为三项之和，单批最多 50,000 XP。生存服槽位 1 只可提交 `username`、`batchId`、`careerDelta`。 |

同一节点对同一玩家重发相同 `batchId` 只记一次经验。赛季经验归入事件发生时的赛季，延迟上传跨季批次时仍保留生涯经验。
