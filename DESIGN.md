# Visual Direction

Dial: ENERGY 1 / RHYTHM 2 / MOTION 1

## Product Character
Emby Media Downloader is a local-first media utility. The browser extension sits beside Emby's web player and inside a compact toolbar popup, so its visual voice is calm, high-contrast, and utilitarian: clear file metadata, direct actions, and unmistakable transfer status without visual noise.

## Palette
Core neutral slate canvas and card surfaces paired with one sea-teal accent reserved for the primary save action and active progress indicator. No purple, no yellow, and no amber. Both dark and light themes are first-class and switchable in the popup and chunk page.

### Dark Theme (default)
- Canvas: `#0D1418`
- Surface / card: `#142026`
- Recessed input / track: `#1A2A32`
- Subtle hairline: `#2A3E48`
- Control border: `#6A9AA8`
- Primary text: `#EFF5F7`
- Secondary text: `#A8BFC9`
- Muted caption text: `#8FAAB6` (canvas) / `#94B0BC` (surface)
- Primary accent: `#38C6B6` (hover `#58D5C7`), ink `#061F1E`
- Secondary action: `#1B3038` fill, `#6A9AA8` border, `#D8F3EF` text
- Error surface: `#3B1E1E` fill, `#D97570` border, `#FFDAD6` text
- Success text: `#6EE0D2`
- Focus ring: `#A8F5EC`

### Light Theme
- Canvas: `#F4F7F8`
- Surface / card: `#FFFFFF`
- Recessed input / track: `#EBF1F4`
- Subtle hairline: `#C5D4DB`
- Control border: `#567482` (surface) / `#526E7C` (recessed)
- Primary text: `#102027`
- Secondary text: `#3A515C`
- Muted caption text: `#48606B`
- Primary accent: `#0B6E68` (hover `#085853`), ink `#FFFFFF`
- Secondary action: `#E6F2F1` fill, `#567482` border, `#0B4240` text
- Error surface: `#FCECEB` fill, `#C0453E` border, `#7D1E19` text
- Success text: `#0A665F`
- Focus ring: `#085853`

## Typography & Layout
- Native system UI sans (`system-ui, -apple-system, sans-serif`) for instant first paint inside the extension popup and native script rendering across Latin and Arabic titles.
- RTL-safe layout (`dir="auto"` on media titles and subtitle track labels) so Arabic and mixed-script titles align naturally.
- Deliberate radius hierarchy: `12px` for cards, `8px` for primary buttons and inputs, `6px` for secondary controls and compact tags.
- Identity motif: crisp 1px structural borders with sea-teal progress rails and a clean single-stroke download glyph carried over from the original extension icon.
- Motion: hover and state transitions only (MOTION 1), suppressed under `prefers-reduced-motion: reduce`.
