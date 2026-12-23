# AI Weekly Limits and Paid Credits

## 配置

所有用户按原有个人周额度的 80% 发放（`qapi.llm.personal-weekly-percent=80`）。基数 160/240 对应 QQ 访客 128 Units、正式 QO 192 Units；周一北京时间 00:00 切换。个人百分比在活动倍率之后计算；正数向下取整至少 1 Unit，基数为零仍为零。群共享周池、已使用账目和购买的永久 Paid Credits 保持原值。

圣诞限时活动从 2026-12-25 00:00:00 至 2027-01-03 23:59:59（UTC+8，起止均含），将 QQ 额度提高到 256 Units/周、QO 账户额度提高到 384 Units/周；启用的试点群组共享上限也同步翻倍。活动结束后自动恢复常规上限，不重置已用额度。周一北京时间 00:00 以周账本自然切换。Paid Credits 不过期且不参与活动倍率。

### 访客 5 小时窗口

首次成功受理对话或扣除生图费用时开始，五小时后下一次成功受理开启新窗口。资格取决于同一 QQ UID 的正式 QO 绑定；注册后无需等待旧窗口结束。窗口按本人有效周额度的 20% 四舍五入到整 Units，默认 26；例如新窗口中的首条对话预留 1 Unit 后，仍可受理默认成本 25 Units 的图片。对话的真实结算可超过预留，后续请求再按剩余量决定。群池或付费余额可用于付款，仍计入访客本人窗口。系统摘要和群消息评级由系统路径处理。

Reset 卡只重置周用量。旧窗口的延迟结算、失败退款和系统对账更新原请求的账，不影响新窗口。见 [Reset 卡接口](RESET_CARDS.md)。

**上线：** 访客五小时限额默认开启。单实例无需配置；多实例滚动升级时，可先在所有能受理或对账的 QAPI 实例显式设为 `qapi.llm.guest-five-hour.enabled=false`，全部升级并确认数据库初始化成功后，统一移除覆盖或改设为 `true`。数据库账号需有建表、添加保留单字段的权限；幂等迁移保留现有余额、购买流水和用量。上线后用测试访客验证 `quota_5h`、拦截和 `Retry-After`。

**回滚：** 所有实例先统一关闭开关，保留新代码和数据表，让所有已标记的对话及生图继续在原窗口结算或退款。确认在途请求和待对账请求处理完毕后再回退程序版本。个人周比例可以独立恢复为 100。

服务端 `data/llm/providers.json` 用 `working` 独立绑定模型档位：

```json
"working": {
  "fast": { "provider": "deepseek", "model_id": "deepseek-flash" },
  "thinking": { "provider": "google", "model_id": "gemini-2.5-pro" }
},
"summary": {
  "provider": "deepseek",
  "model_id": "deepseek-flash"
}
```

每个 provider 在 `models` 中按 `model_id` 声明模型、协议、推理设置与价格。`working` 可以把两个档位路由到不同 provider；`summary` 单独引用 provider 和 model_id。每个可计费模型的 `models.<model_id>.pricing` 都应配置准确的人民币价格：

```json
"pricing": {
  "inputCnyPerMillion": 1,
  "outputCnyPerMillion": 3,
  "cachedInputCnyPerMillion": 0.1,
  "callCostCny": 0
}
```

以上数字只说明字段格式，不是模型报价。部署前按实际 API 供应商账单配置全部模型（含摘要模型），外币价格需先换算为人民币。`callCostCny` 用于每次调用固定成本；token 之外的搜索等费用须包含在供应商计价配置中。价格在一次请求内保持同一配置快照。缺失模型计价时阻止聊天调用，摘要则跳过。

聊天返回 `pricing_unavailable` 表示所选路由的 `models.<model_id>.pricing` 缺失，不是 QQ 用户未注册或每周额度不足。服务端日志会指出 provider、档位和模型；在实际部署的 providers.json 中补充供应商计价后，配置热重载即可恢复。`quota_unavailable` 则表示额度扣额失败；服务端记录失败类别与 SQL 状态/错误码，不记录令牌或请求内容。取消请求继续传播取消状态。

当前 DeepSeek 配置可直接把 [带计价的 models 配置](examples/deepseek-models-priced.json) 放到 `data/llm/providers.json` 的 `providers.deepseek.models`。这是 models 片段，不是整个 providers.json；端点、tokenFile 与其他供应商配置保留。报价核对于 2026-09-13 的 [官方人民币价格表](https://api-docs.deepseek.com/zh-cn/quick_start/pricing/)：Flash 空闲缓存输入/未缓存输入/输出为 0.02/1/4 元每百万 tokens，Pro 为 0.15/4.5/13.5 元；高峰均为两倍。`pricing.schedule` 显式声明时区、ISO 星期（1=周一）及起止时间，高峰区间含起点、不含终点。每次请求在预留前固定计价，跨时段结算使用同一价格，避免重复应用倍数。不为其他供应商猜测价格；未配置计价的摘要仍跳过。

Kotshi 普通聊天用 `auto` 调用 Decisions API，根据请求复杂度选择 `fast` 或 `thinking`。决策请求失败或无效时选择 `fast`，Decision 调用作为服务端开销，不计入用户额度。模型的 `reasoning.defaultEffort` 与 `reasoning.maxEffort` 控制默认推理强度和网页请求上限。QQ 入口始终关闭思考。前端只显示档位别名，不发送上游模型名。

官方参考：[DeepSeek models/pricing](https://api-docs.deepseek.com/quick_start/pricing)、[Gemini OpenAI compatibility](https://ai.google.dev/gemini-api/docs/openai)、[Afdian API](https://guide.afdian.com/creator/developer)。Webhook RSA 公钥和 `custom_order_id` 行为依据本次提供的开发者文档。

## 爱发电

配置固定读取服务端工作目录下的 `data/afdian.json`，不读取爱发电环境变量或 Spring properties。可从 [配置示例](examples/afdian.json) 复制并填写：

```json
{
  "userId": "",
  "apiToken": "",
  "queryUrl": "https://ifdian.net/api/open/query-order",
  "packs": {
    "5": {
      "skuId": "",
      "checkoutUrl": ""
    },
    "10": {
      "skuId": "",
      "checkoutUrl": ""
    },
    "20": {
      "skuId": "",
      "checkoutUrl": ""
    }
  }
}
```

`userId` 和 `apiToken` 来自开发者后台。`packs` 的键为价格，`skuId` 和 `checkoutUrl` 对应该档商品；Credits 数量仍固定为 350、800、1800。`queryUrl` 可省略，默认使用 `https://ifdian.net/api/open/query-order`。

配置在服务启动时读取，修改后重启后端生效。文件缺失或对应 SKU/购买链接留空时，该档购买不可用；已有文件格式或 URL 无效时启动报错。实际配置文件已加入 `.gitignore`，仓库保留无凭据示例。

Checkout URL 是每档商品的 HTTPS 购买链接，必须指向 ifdian.net、afdian.com 或 afdian.net，不能预含 custom_order_id 或 fragment。后台将购买意向 UUID 添加为 custom_order_id；不使用客户端提供的 QQ ID 作为充值归属。爱发电商品应为售卖类型，订单只有一个 SKU、数量 1、实付金额分别为 5.00、10.00、20.00；不接受折扣金额或兑换码替代现金。

开发者后台回调固定配置为 `https://<API域名>/hooks/afdian`。查询 API 地址可配置为原 afdian.com 域名。凭据只保存在服务端，Webhook 内容不参与最终余额更新。验签、官方查询在数据库事务之前进行；购买意向、订单、余额、credit ledger 在一个事务内提交。

保存地址时不含订单对象的连通性通知返回 `{"ec":200,"em":""}`，不查询订单、不改变余额；含商品订单的通知仍需通过完整验签和官方查询。格式或签名无效返回 400，官方查询或数据库不可用返回 503，并记录不含凭据的失败类别。

普通赞助通知（`product_type: 0`，包括后台的普通赞助测试样例）直接确认收达，不参与 Credits 充值。售卖商品通知仍需完整验签及官方查询。已验签通知的订单暂时不在查询结果中时，写入 `ai_afdian_pending_order` 后返回 `ec=200`，不按通知内容入账；队列写入失败仍返回 503。

后台每 30 秒检查待核验订单，每批最多 10 个，失败后逐步延长重试间隔至最多 1 小时；队列跨进程重启保留。查询到真实订单后执行原有 SKU、金额和购买意向验证与幂等充值。验证不匹配的记录标记为 `review` 供人工核对，其他查询失败继续重试。测试订单查询为空也只会排队，不增加 Credits。

三档充值为 ¥5/350、¥10/800、¥20/1800，没有 ¥50 档。

## 准入、结算和成本统计

使用 `BigDecimal` 计算成本，Units 向上取整且至少 1。缓存命中 token 单独计价；输出 token 已包含 reasoning，不再次相加。Chat Completions、Responses、Anthropic 多轮工具调用累计 Usage。

`ai_quota_account` 保存 Paid Credits；`ai_weekly_usage` 按用户/周保存已用及预留 Units；`ai_quota_reservation` 保存预留池拆分及真实 provider/model。`ai_usage` 保存真实 token、成本与最终扣费；`ai_credit_ledger` 保存充值、消费、退款。所有用户扣费操作先锁用户账户，再更新周账本与成本统计。

所有聊天入口统一原子预留 1 Unit，准入只取决于该 QQ UID 的共享周额度、Paid Credits 和并发状态，不根据上下文长度或最大输出上限预占费用。每轮完成后按完整上游 Usage 结算，1 Unit 预留不代表每轮固定收费 1 Unit。

已通过准入的单轮对话允许透支：先使用可用周额度，再使用可用 Paid Credits，差额计入本周已用 Units，`remaining` 可以为负。本轮正常返回，不因真实成本超过余额转为 pending；后续请求仍检查共享余额。负周额度随下周账本重置，Paid Credits 不扣为负数。并发已准入请求也各自完整结算。

已取消全站月预算限额。`ai_free_budget.actual_cost` 和 `reserved_cost` 仅统计真实及预留免费成本，不限制 Fast、Thinking、结算或后台摘要。跨池请求按免费 Units 占全部 Units 的比例拆分真实成本，Paid 部分不计入免费成本；摘要等后台调用通过 `ai_system_usage` 记录。

预估不能保证和供应商实际计费完全一致（尤其图片、工具新增上下文、搜索费用和缺失 Usage）。缺失 Usage 或数据库结算失败仍保留预留为 pending；账户设置读取和 Reset 卡兑换会自动幂等重试已有完整 Usage 的记录，也可通过 reconcile 接口重试，无需先充值。没有 Usage 且超过 30 分钟的 pending 请求会按失败退款并标记为 `refunded`，未超时的记录及未知供应商费用仍需运营核对；不要直接删除预留或自动按估值收费。

失败退款与结算幂等，退款始终操作请求原所属周及原月预留，不影响新周。当前未提供历史付费余额迁移，因为原系统没有付费账本。
