---
name: "Noise Buds Monochrome"
description: "Minimalist pure-black and charcoal monochrome design system for the Noise Air Buds Pro 6 Bluetooth battery monitoring Android application."
---

## Overview

**Noise Buds** is a precision-engineered, dark-mode-only consumer electronics utility designed exclusively for the **Noise Air Buds Pro 6**. The interface pairs pure-black OLED negative space with restrained dark-charcoal surfaces, softly lit 3D hardware renders, and crisp monochrome typography. Every screen prioritizes instant battery legibility, Android-native tactile clarity, and zero decorative color noise.

## Colors

The palette is strictly monochrome to keep focus on the slate-black Noise Air Buds Pro 6 hardware and battery telemetry. No colorful gradients, neon accents, or blue highlights are permitted.

- **Surface (`#000000`):** Pure black OLED screen background.
- **Surface Container (`#24262C`):** Dark charcoal card surfaces with restrained borders.
- **Primary (`#45474D`):** Medium-dark gray interactive button fill.
- **On Surface (`#E8E8EF`):** Off-white primary text, percentages, and active progress fills.
- **On Surface Variant (`#A7A9B2`):** Muted light gray secondary labels, timestamps, and metadata.

```yaml
colors:
  surface: "#000000"
  on-surface: "#E8E8EF"
  surface-container: "#24262C"
  surface-container-high: "#2E3036"
  on-surface-variant: "#A7A9B2"
  primary: "#45474D"
  on-primary: "#E8E8EF"
  outline: "#34363E"
  outline-variant: "#2C2E35"
  accent: "#E8E8EF"
  on-accent: "#000000"
```

## Typography

**Geist** provides clean, high-precision neo-grotesque legibility for headlines, battery percentages, and Android UI controls. **Geist Mono** is used for MAC addresses, BLE UUIDs, timestamps, and raw hexadecimal payloads. All numeric readouts use `tabular-nums`.

```yaml
typography:
  display-lg:
    fontFamily: "Geist"
    fontSize: 40px
    fontWeight: 600
    lineHeight: 44px
    letterSpacing: -0.75px
  display-lg-mobile:
    fontFamily: "Geist"
    fontSize: 32px
    fontWeight: 600
    lineHeight: 36px
    letterSpacing: -0.5px
  headline-md:
    fontFamily: "Geist"
    fontSize: 22px
    fontWeight: 600
    lineHeight: 28px
    letterSpacing: -0.25px
  title-sm:
    fontFamily: "Geist"
    fontSize: 16px
    fontWeight: 600
    lineHeight: 22px
    letterSpacing: 0px
  body-md:
    fontFamily: "Geist"
    fontSize: 14px
    fontWeight: 400
    lineHeight: 20px
    letterSpacing: 0px
  label-md:
    fontFamily: "Geist"
    fontSize: 12px
    fontWeight: 600
    lineHeight: 16px
    letterSpacing: 0.75px
  label-sm:
    fontFamily: "Geist"
    fontSize: 11px
    fontWeight: 500
    lineHeight: 14px
    letterSpacing: 0.5px
  mono-sm:
    fontFamily: "Geist Mono"
    fontSize: 12px
    fontWeight: 400
    lineHeight: 18px
    letterSpacing: 0px
```

## Layout & Spacing

Mobile-first single-column layout (`390px` Android portrait frame) built on an `8px` base grid with `4px` micro-steps. Cards use `16px` internal padding and `12px` vertical gaps, framed by `20px` horizontal screen margins.

```yaml
spacing:
  xs: 4px
  sm: 8px
  md: 12px
  lg: 16px
  xl: 20px
  2xl: 24px
  3xl: 32px
```

## Elevation & Depth

Depth is achieved through tonal stepping (`#000000` canvas → `#24262C` charcoal cards → `#2E3036` elevated tracks) paired with subtle `1px` `#34363E` borders and soft 3D parallax elevation on product renders. No drop-glows or colored shadows.

## Shapes

Rounded hardware-inspired geometry with `16px` card corners, `12px` primary button corners, and `9999px` pill progress bars and status indicators.

```yaml
rounded:
  sm: 8px
  DEFAULT: 12px
  md: 16px
  lg: 20px
  full: 9999px
```

## Motion & Micro-interaction

Interactions are crisp, mechanical, and responsive, honoring `prefers-reduced-motion`. Scroll-driven 3D parallax subtly shifts product render Z-depth and tilt without causing layout shifts.

```yaml
motion:
  state-change:
    duration: 120ms
    delay: 0ms
    timingFunction: ease-out
  parallax-tilt:
    duration: 180ms
    delay: 0ms
    timingFunction: cubic-bezier(0.2, 0, 0, 1)
```

## Voice & Content Strategy

Concise, technical, and calm. Battery percentages and connection states lead; status labels use sentence case (`Not Charging`, `Battery Available`, `Connected`), while section headers and action buttons use crisp uppercase (`LEFT BUD`, `SCAN NOW`).

## Components

Component implementations live as individual HTML sticker sheet files in
`components/`. Each file contains the canonical, styled HTML components with
`<!-- COMPONENT: name -->` comment markers. Read each file before use.

- **Badge** → `@components/badge.html` — `badge-numeric`, `badge-dot`
- **Button** → `@components/button.html` — `button-primary`, `button-icon`, `button-with-icon`
- **Card** → `@components/card.html` — `card-elevated`, `card-action`, `card-interactive`, `card-interactive-2`
- **Typography** → `@components/typography.html` — `typography-display`, `typography-body`, `typography-label`
