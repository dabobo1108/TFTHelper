# 云顶棋路助手 · 安卓平板版（TFTHelper v1.1 + Riot API 自动数据管线）

专为 **Android 平板**（Android 10–15，横屏大屏）设计的纯视觉只读 *Teamfight Tactics Mobile*（国际服 TFT 手游）实时对局助手。全程在平板本机运行，**无需电脑投屏**、不读取游戏内存、不自动点击。

## 核心亮点
- **海克斯卡牌正上方直出贴标**：点「海克斯」后，直接在三张海克斯卡牌正上方悬浮绘制 `必拿 / 推荐 / 建议刷新 + 阶段均名` 彩色标签。
- **dHash 画面变化触发盯牌 + 命中提示音**：220ms 监测商店像素指纹，未刷新跳过 OCR 省电，按 D 瞬间出绿框并播放提示音。
- **6 大独立识别框**：顶部阶段栏、底部金币与人口区、右侧血量栏、海克斯区、商店 5 卡槽、左侧装备栏，支持可视化拖动校准。
- **「标记有同行」一键降权变阵** + **左侧散件栏 HSV 自动估测** + **前期过渡打工与站位要点**。
- **CommunityDragon + Riot 官方 TFT API 每日自动同步**：GitHub Actions 每天定时拉取最新版本号、双语词库及高分段（王者/宗师）真实对局统计，自动更新阵容梯度、均名、前四率与热门成装，平板端免重装 App 一键热更新。

## 如何免费申请 Riot API Key 并配置到 GitHub（约 3 分钟）
1. 打开 [Riot Developer Portal](https://developer.riotgames.com/) 并使用你的拳头账号登录。
2. 登录后首页自带一个 24 小时有效的 Development Key（可先试跑）；如需**永久不过期**的免费 Key，点击 **Register Product → Personal API Key**，填写个人研究/数据统计用途并提交（免费，限流 100 次 / 2 分钟，脚本已内置自动限流退避）。
3. 复制申请到的 `RGAPI-xxxxxxxx-...` 密钥。
4. 打开你的 GitHub 仓库 → **Settings → Secrets and variables → Actions → New repository secret**：
   - Name 填：`RIOT_API_KEY`
   - Secret 填：粘贴你的 `RGAPI-...` 密钥，保存。
   - （可选）在旁边的 **Variables** 标签新建 `RIOT_PLATFORM` 填入服务器代号（默认 `na1`，可选 `kr`、`euw1`、`sg2`、`tw2`、`jp1`）。
5. 进入仓库 **Actions → Sync TFT Meta JSON (CommunityDragon + Riot API) → Run workflow** 即可立即触发一次同步；此后每天北京时间中午 12:00 自动执行。
6. 在平板 App 首页第 2 栏「热更新地址」填入你的仓库 Raw 地址：
   `https://raw.githubusercontent.com/<你的用户名>/TFTHelper/main/meta/tft_meta_latest.json`
   点击 **「保存并检查热更新」** 即可秒更最新数据。
