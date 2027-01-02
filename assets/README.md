# dotsh assets

Artwork and generated screenshots for the [root README](../README.md).

## Layout

| A: ds key | B: Folded prompt | C: Dotfile stack |
| --- | --- | --- |
| <img src="logo-a.svg" width="32" height="32" alt="Yellow key with ds in a matching cutout"> | <img src="logo-b.svg" width="32" height="32" alt="Folded shell prompt with a yellow cursor"> | <img src="logo-c.svg" width="32" height="32" alt="Overlapping files with a yellow dot"> |

[The banner](banner.png) uses A. To swap it, replace the artwork inside `banner-mark` in
[`banner.svg`](banner.svg) with the shapes from B or C, leaving the nested SVG's position,
size and `viewBox` intact. The banner is self-contained, so it can be used as an image.

## Usage

Install Babashka (`bb`), librsvg (`rsvg-convert`), and DejaVu Sans Mono. From the repo root:

```sh
rsvg-convert --output assets/banner.png assets/banner.svg
bb assets/screenshots.clj
```

[`screenshots.clj`](screenshots.clj) renders the real dotsh view at 104×25 cells and converts
its truecolour output to SVG and PNG in [`screenshots/`](screenshots/). It uses a fixed
fictional host, reports, install progress and checkout version, plus the repository's `dev/base` README.
It does not launch dotsh, query the running system or perform an install.

[Modules](screenshots/modules.png) · [Doctor](screenshots/doctor.png) ·
[Drift](screenshots/drift.png) · [Install](screenshots/install.png) · [About](screenshots/about.png)

## Licence

[AGPL-3.0](../LICENSE).
