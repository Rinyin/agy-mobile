# Official Google Antigravity Icon Specification

> **Source**: Public official website `https://antigravity.google` (fetched 2026-12-01 UTC / 2026-12-02 CST; zero local `~/.gemini/` files accessed).  
> **Purpose**: Authoritative vector geometry, color palette, and Android Adaptive Icon mapping for `agy-mobile/app/src/main/res/`.

---

## 1. Official Public Asset URLs

All assets below are declared directly in `<head>` of `https://antigravity.google/`:

| Asset | Official URL | Format & Dimensions | Background |
| :--- | :--- | :--- | :--- |
| **Primary Vector Favicon** | `https://antigravity.google/favicon.svg` | SVG (`viewBox="0 0 136 136"`, 5.0 KB) | `#FFFFFF` circle (switches to `#000000` in dark `prefers-color-scheme`) |
| **High-Res Brand Mark PNG** | `https://antigravity.google/assets/image/antigravity-logo.png` | PNG RGBA **`276 × 276`** (32 KB) | **Transparent** (`rgba(0,0,0,0)` corners), opaque bbox `x=[38..237], y=[46..229]` |
| **Apple Touch Icon** | `https://antigravity.google/apple-touch-icon.png` | PNG RGBA **`180 × 180`** (17 KB) | **Transparent** (`rgba(0,0,0,0)` corners) |
| **Inline Brand Mark SVG** | Inline in `https://antigravity.google/` (`viewBox="0 0 180 180"`) | Exact canonical silhouette `<path>` + `<clipPath>` | Transparent |

---

## 2. Canonical Official Vector Geometry

### 2.1 Official Silhouette Path (`viewBox="0 0 180 180"`)

Exact canonical Antigravity curved "A" arch path from `https://antigravity.google/`:

```text
M144.248 149.062C151.748 154.688 162.998 150.938 152.685 140.625C121.748 110.625 128.31 28.125 89.8727 28.125C51.4352 28.125 57.9977 110.625 27.0602 140.625C15.8102 151.875 27.9977 154.688 35.4977 149.062C64.5602 129.375 62.6852 94.6875 89.8727 94.6875C117.06 94.6875 115.185 129.375 144.248 149.062Z
```

- True Bézier bounding box in `180×180`: `x ∈ [22.50, 156.83]` (`w = 134.33`), `y ∈ [28.12, 151.88]` (`h = 123.75`), geometric center `(89.67, 90.00)`.
- `favicon.svg` (`viewBox="0 0 136 136"`, inside `<g transform="translate(12 10)">`) uses the exact same curve scaled by `112/180`:
  ```text
  M89.6992 93.695C94.3659 97.195 101.366 94.8617 94.9492 88.445C75.6992 69.7783 79.7825 18.445 55.8659 18.445C31.9492 18.445 36.0325 69.7783 16.7825 88.445C9.78251 95.445 17.3658 97.195 22.0325 93.695C40.1159 81.445 38.9492 59.8617 55.8659 59.8617C72.7825 59.8617 71.6159 81.445 89.6992 93.695Z
  ```

---

## 3. Official Color Palette & Visual Blend Map

### 3.1 Exact Hex Colors Declared in `favicon.svg`

The official SVG paints the arch with a `#3186FF` base fill masked over 10 Gaussian-blurred Google 4-color regions:

| Region | Official SVG Hex | Role |
| :--- | :--- | :--- |
| **Base / Bottom Legs / Inner Arch** | **`#3186FF`** (highlight `#749BFF`) | Vibrant Google Blue spanning both lower legs and rising through the center arch |
| **Upper-Left Flank** | **`#00B95C`** | Google Green blending from lower-left blue up into yellow apex |
| **Top-Left / Apex** | **`#FBBC04`**, **`#FFE432`**, **`#FFEE48`** | Warm Google Yellow / Gold crowning the top-left of the arch |
| **Upper-Right Flank** | **`#FC413D`** | Google Red blending across top-right into soft violet-blue |
| **Icon Background** | **`#FFFFFF`** | Crisp white surface (light default in `favicon.svg`; matches Android Adaptive Icon white canvas) |

### 3.2 Sampled Pixel Colors from Official `antigravity-logo.png` (`276×276`)

Verified directly against the rendered official PNG:
- Apex center `(50%, 19%)`: `#EC7F30` (warm yellow-orange-red crest)
- Apex left `(44%, 22%)`: `#CFAD35` (yellow-green transition)
- Upper-left slope `(37%, 36%)`: `#5EB286` (soft emerald green)
- Mid-left slope `(32%, 54%)`: `#3193DE` (teal-blue transition)
- Lower-left foot `(22%, 78%)`: `#3087FA` (Google Blue)
- Center arch body `(50%, 46%)`: `#3588F3` (rich blue rising into center)
- Apex right `(57%, 23%)`: `#EA5C42` (warm red-orange)
- Upper-right slope `(63%, 36%)`: `#B56383` (red-to-blue blend)
- Mid-right slope `(68%, 52%)`: `#5F88EC` (periwinkle blue)
- Lower-right foot `(78%, 78%)`: `#3487FF` (Google Blue)

---

## 4. Android Adaptive Icon & Notification Icon Implementation Guide

### 4.1 Exact Pre-Scaled `pathData` (Ready for Android VectorDrawable)

#### A. Adaptive Icon Foreground & Monochrome (`108dp × 108dp`, `viewportWidth="108"`, `viewportHeight="108"`)
- Scaled from canonical `180×180` path (`scale = 0.34311`, `tx = 23.23`, `ty = 22.62`).
- Resulting bounding box: **`x ∈ [30.95, 77.05]` (`46.09dp` wide)**, **`y ∈ [32.27, 74.73]` (`42.46dp` tall)**, optically centered at `(54.0, 53.5)`.
- Verified max radial distance from `(54, 54)` across all curve points: **`30.47dp <= 33dp` safe circle** (guaranteed zero clipping under circular, squircle, rounded-square, and teardrop launcher masks).

```text
M72.73,73.76C75.30,75.70 79.16,74.41 75.62,70.87C65.01,60.58 67.26,32.27 54.07,32.27C40.88,32.27 43.13,60.58 32.52,70.87C28.66,74.73 32.84,75.70 35.41,73.76C45.39,67.01 44.74,55.11 54.07,55.11C63.40,55.11 62.76,67.01 72.73,73.76Z
```

#### B. Status Bar Notification Silhouette (`24dp × 24dp`, `viewportWidth="24"`, `viewportHeight="24"`)
- Monochrome solid `#FFFFFF` (Android tints status bar icons automatically).
- Bounding box: `x ∈ [2.40, 21.60]` (`19.20dp` wide), `y ∈ [3.16, 20.84]` (`17.68dp` tall), centered at `(12, 12)`.

```text
M19.80,20.44C20.87,21.25 22.48,20.71 21.01,19.24C16.59,14.95 17.52,3.16 12.03,3.16C6.54,3.16 7.47,14.95 3.05,19.24C1.44,20.84 3.19,21.25 4.26,20.44C8.41,17.63 8.14,12.67 12.03,12.67C15.92,12.67 15.65,17.63 19.80,20.44Z
```

### 4.2 Reproducing the 4-Color Mesh Glow in Android VectorDrawable (`ic_launcher_foreground.xml`)

Because Android `VectorDrawable` XML does **not** support SVG `<feGaussianBlur>` filters or `<mask>`, use a `<group>` with `<clip-path>` set to the exact `108×108` silhouette above, and stack layered `android:type="radial"` gradients (`xmlns:aapt="http://schemas.android.com/aapt"`) with alpha-0 outer stops (`#00...`) to faithfully reproduce the official soft 4-color mesh blend at infinite vector resolution:

1. **`ic_launcher_background.xml`**: Crisp solid `#FFFFFF` (108×108 vector or `@android:color/white`).
2. **`ic_launcher_foreground.xml`** (`108dp × 108dp`, `xmlns:aapt="http://schemas.android.com/aapt"`):
   - `<group>` containing `<clip-path android:pathData="<108x108 path above>"/>`
   - **Base layer**: `<path android:pathData="M0,0H108V108H0Z" android:fillColor="#3186FF"/>`
   - **Upper-left Green radial glow**: center `(39.0, 48.0)`, radius `18.5`, stops `#F000B95C` (0.0) -> `#9900B95C` (0.50) -> `#0000B95C` (1.0)
   - **Upper-right Red radial glow**: center `(65.8, 40.5)`, radius `18.5`, stops `#F5FC413D` (0.0) -> `#A6FC413D` (0.52) -> `#00FC413D` (1.0)
   - **Top-left Apex Yellow radial glow**: center `(48.5, 33.8)`, radius `15.5`, stops `#FFFBBC04` (0.0) -> `#B3FFE432` (0.48) -> `#00FFE432` (1.0)
   - **Lower-center Blue radial lift**: center `(54.1, 59.7)`, radius `19.5`, stops `#F03186FF` (0.0) -> `#993186FF` (0.52) -> `#003186FF` (1.0) (preserves the smooth blue arch rising into the center just like `antigravity-logo.png`).
3. **`mipmap-anydpi-v26/ic_launcher.xml` & `ic_launcher_round.xml`**:
   - Reference `<background android:drawable="@drawable/ic_launcher_background"/>`, `<foreground android:drawable="@drawable/ic_launcher_foreground"/>`, and optionally `<monochrome android:drawable="@drawable/ic_launcher_monochrome"/>` (Android 13+ themed icon using the exact `108×108` silhouette path in solid `#000000` / `#FFFFFF`).
   - Since `minSdk = 26`, adaptive icons in `mipmap-anydpi-v26/` are natively supported on 100% of supported Android devices.
4. **`drawable/ic_notification.xml`**:
   - Uses the exact `24×24` monochrome `#FFFFFF` silhouette path above.
