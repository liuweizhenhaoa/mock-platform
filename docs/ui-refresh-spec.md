# UI Refresh Spec

本规范约束 Mock Platform 管理台的视觉 token、应用壳层、信息架构与通用组件模式。后续页面改造以本文为准；新增页面不得绕开 token 与通用组件。

## 1. 设计 token

### 1.1 品牌与语义色

| Token | 值 | 用途 |
|---|---|---|
| `--mp-brand` | `#1D3557` | 顶栏、品牌标识、登录页主色 |
| `--mp-primary` | `#2563EB` | 主按钮、链接、选中态、焦点 |
| `--mp-primary-hover` | `#1D4ED8` | 主按钮 hover |
| `--mp-primary-active` | `#1E40AF` | 主按钮 pressed |
| `--mp-primary-soft` | `#EFF4FF` | 选中底、浅色主操作底 |
| `--mp-success` | `#15803D` | 成功、在线、已启用 |
| `--mp-success-soft` | `#ECFDF3` | 成功浅底 |
| `--mp-warning` | `#B45309` | 警告、待处理、兼容期 |
| `--mp-warning-soft` | `#FFFAEB` | 警告浅底 |
| `--mp-danger` | `#B91C1C` | 错误、删除、离线、失败 |
| `--mp-danger-soft` | `#FEF2F2` | 危险浅底 |
| `--mp-info` | `#1D4ED8` | 信息、提示 |

### 1.2 文本

| Token | 值 |
|---|---|
| `--mp-text` | `#1F2933` |
| `--mp-text-secondary` | `#52606D` |
| `--mp-text-tertiary` | `#7B8794` |
| `--mp-text-disabled` | `#B0B8C4` |
| `--mp-text-inverse` | `#FFFFFF` |

正文与说明文字必须满足 WCAG AA（4.5:1）。`--mp-text-tertiary` 只用于非关键元信息、占位与禁用态；列表说明文字使用 `--mp-text-secondary`。

### 1.3 背景与边框

| Token | 值 |
|---|---|
| `--mp-bg-page` | `#F5F7FA` |
| `--mp-surface` | `#FFFFFF` |
| `--mp-surface-hover` | `#F2F5F9` |
| `--mp-surface-selected` | `#EAF1FE` |
| `--mp-border` | `#D9E2EC` |
| `--mp-border-light` | `#E9EEF4` |

### 1.4 字号与行高

| 字号 | 行高 | 用途 |
|---|---|---|
| 12px | 18px | 元信息、标签 |
| 13px | 20px | 表格、表单辅助 |
| 14px | 22px | 正文、表单、按钮 |
| 16px | 24px | 区块标题 |
| 20px | 28px | 页面标题 |
| 24px | 32px | 登录/空态大标题 |

### 1.5 间距、圆角、阴影

- 间距刻度：4 / 8 / 12 / 16 / 20 / 24 / 32。
- 圆角只允许 4 / 6 / 8 px（`--mp-radius-sm/base/lg`）。
- 阴影只用于浮层：`0 1px 2px rgba(16, 24, 40, .06)`；卡片默认无阴影，用 1px 边框分层。
- 表格统一一档密度：表头 40px、行高 40px、字号 13px；不再按页面自行切换 `size`。
- 业务样式禁止散落 hex，全部引用 `tokens.css`（tokens 文件本身除外）。

## 2. 壳层与信息架构

- 顶栏：56px，`--mp-brand` 背景；左侧 logo；中间唯一一处项目/环境两段式选择器；右侧“帮助”入口 + 用户标识（本机模式显示“本机用户/本机”）。
- 侧栏：216px，四组：
  1. 运行态：概览、生效中的 Mock、调用日志
  2. 规则配置：HTTP Mock、方法 Mock、消息 Mock、缓存 Mock
  3. 接入调试：调试台、Agent 接入、活动流
  4. 管理：项目与成员、Token、回收站、设置
- 内容区：padding 24px，最大宽度 1440px，居中；`PageHeader` 固定 56px：标题 20/600 + 单行 12px 灰色副标题 + 右侧主操作。
- 面包屑只在详情层级出现（上级模块 > 详情）；列表页不显示；项目/环境不在标题和面包屑重复。
- `/` 重定向到当前项目/环境的概览；没有项目时落到项目与成员页。
- 设置独立路由 `/settings`；项目与成员 `/projects`；Token `/tokens`。
- 项目表“切换”同时更新 store 与 URL。

## 3. 通用组件（`frontend/src/components/ui`）

### PageHeader
属性：`title`、`subtitle`；插槽：`subtitle`、`actions`。用于所有页面头部，替代自由拼装的 `.page-head`。

### EmptyState
属性：`title`、`description`；插槽：`actions`（必须给出下一步主操作）。用于“没有数据”而非“加载失败”。

### ErrorState
属性：`title`、`message`；事件：`retry`。必须展示原因与重试按钮，不得只依赖全局 toast。

### LoadingSkeleton
属性：`rows`。用于首屏统计/列表加载，替代空白转圈。

### TableToolbar
插槽：`left`（筛选、搜索）、`right`（刷新、主操作）。批量操作在选择后出现在 `left` 的 `selection` 插槽。

### StatusTag
属性：`status`、`label`。统一映射 success / warning / danger / info / neutral，禁止在页面里手写颜色。

### DrawerForm
属性：`modelValue`、`title`、`subtitle`、`size`（默认 900px）、`dirty`、`tabs`、`activeTab`；插槽：默认、`footer`。
- 顶部自定义标题 + tabs；
- 内容区独立滚动，页脚吸附；
- 关闭时若有未保存修改，弹出确认；
- 保留 `.el-drawer__footer` 类名兼容既有验收脚本。

### 表格列策略
- 决策列固定左侧，最多 2 列（通常是选择列 + 名称/类名）。
- 操作列固定右侧，宽 160px；行操作 = 编辑 + 更多。
- 其他低频列（Owner、有效期、响应头、优先级等）进入“列设置”，默认隐藏或按需显示。
- 批量操作放入 `TableToolbar`，不单独占一行。
- 空态、错误态、加载态必须三选一明确呈现，不能“空白表格 + toast”。

### 表单标签
- 规则编辑器统一使用 `label-position="top"`，不再出现 76/90/92/110px 多套左标签宽度。
- 字段错误内联展示在字段下方；保存前统一校验并聚焦第一个错误。
