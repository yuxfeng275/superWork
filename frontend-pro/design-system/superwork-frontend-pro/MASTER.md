# Design System Master File

> **LOGIC:** When building a specific page, first check `design-system/pages/[page-name].md`.
> If that file exists, its rules **override** this Master file.
> If not, strictly follow the rules below.

---

**Project:** SuperWork Frontend Pro
**Generated:** 2026-09-14 10:36:29
**Category:** Internal BU management dashboard

---

## Global Rules

### Color Palette

| Role | Hex | CSS Variable |
|------|-----|--------------|
| Primary | `#2563EB` | `--color-primary` |
| Secondary | `#60A5FA` | `--color-secondary` |
| CTA/Accent | `#0F766E` | `--color-cta` |
| Background | `#F6F8FB` | `--color-background` |
| Text | `#172033` | `--color-text` |

**Color Notes:** Existing SuperWork blue brand with restrained teal action accent; do not introduce unrelated purple/orange branding.

### Typography

- **Heading Font:** AlibabaSans
- **Body Font:** AlibabaSans
- **Mood:** enterprise dashboard, precise, calm, information-dense
- **Source:** Existing project `src/global.less` AlibabaSans declarations; keep the current font loading strategy.

**CSS Import:**
```css
@import url('https://fonts.googleapis.com/css2?family=Fira+Code:wght@400;500;600;700&family=Fira+Sans:wght@300;400;500;600;700&display=swap');
```

### Spacing Variables

| Token | Value | Usage |
|-------|-------|-------|
| `--space-xs` | `4px` / `0.25rem` | Tight gaps |
| `--space-sm` | `8px` / `0.5rem` | Icon gaps, inline spacing |
| `--space-md` | `16px` / `1rem` | Standard padding |
| `--space-lg` | `24px` / `1.5rem` | Section padding |
| `--space-xl` | `32px` / `2rem` | Large gaps |
| `--space-2xl` | `48px` / `3rem` | Section margins |
| `--space-3xl` | `64px` / `4rem` | Hero padding |

### Shadow Depths

| Level | Value | Usage |
|-------|-------|-------|
| `--shadow-sm` | `0 1px 2px rgba(0,0,0,0.05)` | Subtle lift |
| `--shadow-md` | `0 4px 6px rgba(0,0,0,0.1)` | Cards, buttons |
| `--shadow-lg` | `0 10px 15px rgba(0,0,0,0.1)` | Modals, dropdowns |
| `--shadow-xl` | `0 20px 25px rgba(0,0,0,0.15)` | Hero images, featured cards |


### 动效

| 使用场景 | 公共设置 |
|---|---|
| 导航、按钮和卡片的颜色、描边、阴影、透明度和短位移 | `--sw-motion-feedback`，150 毫秒 |
| 高度展开、收起与业务进度条 | `--sw-motion-reveal`，220 毫秒 |
| 周报定位发布区、事项里程碑左右移动 | `preferredScrollBehavior()`，系统要求减少动态效果时立即定位 |
| AI 助手流式文字与跳转最新消息 | 只跟随当前停留在底部的用户，减少动态效果时关闭文字动画并立即定位 |
| 地图循环标记 | `useReducedMotion()`，系统要求减少动态效果时显示静态标记 |

公共令牌用于应用自有样式，组件库沿用自身动画。过渡只列出变化属性。
键盘焦点和状态内容立即出现。用户开启减少动态效果时，自有过渡取消。

---

## Component Specs

### Buttons

```css
/* Primary Button */
.btn-primary {
  background: #2563EB;
  color: white;
  padding: 12px 24px;
  border-radius: 8px;
  font-weight: 600;
  transition: opacity var(--sw-motion-feedback), transform var(--sw-motion-feedback);
  cursor: pointer;
}

.btn-primary:hover {
  opacity: 0.9;
  transform: translateY(-1px);
}

/* Secondary Button */
.btn-secondary {
  background: transparent;
  color: #2563EB;
  border: 2px solid #2563EB;
  padding: 12px 24px;
  border-radius: 8px;
  font-weight: 600;
  transition: border-color var(--sw-motion-feedback), color var(--sw-motion-feedback);
  cursor: pointer;
}
```

### Cards

```css
.card {
  background: #FFFFFF;
  border-radius: 12px;
  padding: 24px;
  box-shadow: var(--shadow-md);
  transition: box-shadow var(--sw-motion-feedback), transform var(--sw-motion-feedback);
  cursor: pointer;
}

.card:hover {
  box-shadow: var(--shadow-lg);
  transform: translateY(-2px);
}
```

### Inputs

```css
.input {
  padding: 12px 16px;
  border: 1px solid #E2E8F0;
  border-radius: 8px;
  font-size: 16px;
  transition: border-color var(--sw-motion-feedback);
}

.input:focus {
  border-color: #2563EB;
  outline: none;
  box-shadow: 0 0 0 3px #2563EB20;
}
```

### Modals

```css
.modal-overlay {
  background: rgba(0, 0, 0, 0.5);
  backdrop-filter: blur(4px);
}

.modal {
  background: white;
  border-radius: 16px;
  padding: 32px;
  box-shadow: var(--shadow-xl);
  max-width: 500px;
  width: 90%;
}
```

---

## Style Guidelines

**Style:** Data-Dense Dashboard

**Keywords:** Multiple charts/widgets, data tables, KPI cards, minimal padding, grid layout, space-efficient, maximum data visibility

**Best For:** Business intelligence dashboards, financial analytics, enterprise reporting, operational dashboards, data warehousing

**Key Effects:** Hover tooltips, chart zoom on click, row highlighting on hover, smooth filter animations, data loading spinners

### Page Pattern

**Pattern Name:** Task-first enterprise workspace

- **Navigation:** Grouped business-domain sidebar; never flatten every page into one menu.
- **Page order:** Context header → KPI/summary strip → filters → primary work surface → detail drawer/modal.
- **Interaction:** Preserve existing API actions and status semantics; layout and component composition may change.

---

## Anti-Patterns (Do NOT Use)

- ❌ Ornate design
- ❌ No filtering

### Additional Forbidden Patterns

- ❌ **Emojis as icons** — Use SVG icons (Heroicons, Lucide, Simple Icons)
- ❌ **Missing cursor:pointer** — All clickable elements must have cursor:pointer
- ❌ **Layout-shifting hovers** — Avoid scale transforms that shift layout
- ❌ **Low contrast text** — Maintain 4.5:1 minimum contrast ratio
- ❌ **Unscoped transitions** — Transition only properties used by the interaction
- ❌ **Invisible focus states** — Focus states must be visible for a11y

---

## Pre-Delivery Checklist

Before delivering any UI code, verify:

- [ ] No emojis used as icons (use SVG instead)
- [ ] All icons from consistent icon set (Heroicons/Lucide)
- [ ] `cursor-pointer` on all clickable elements
- [ ] Hover states with smooth transitions (150-300ms)
- [ ] Light mode: text contrast 4.5:1 minimum
- [ ] Focus states visible for keyboard navigation
- [ ] `prefers-reduced-motion` respected
- [ ] Responsive: 375px, 768px, 1024px, 1440px
- [ ] No content hidden behind fixed navbars
- [ ] No horizontal scroll on mobile
