<div align="center">

[![简体中文](https://img.shields.io/badge/Language-%E7%AE%80%E4%BD%93%E4%B8%AD%E6%96%87-6E7681?style=for-the-badge)](README.md) [![English](https://img.shields.io/badge/Language-English%20%E2%9C%93-2EA043?style=for-the-badge)](README.en.md)

<img src="icon.png" alt="ok-script Toolkit for JetBrains" width="128" height="128">

# ok-script Toolkit for JetBrains

**The JetBrains Platform / PyCharm port of the [ok-script Toolkit](https://github.com/AliceJump/ok-script-toolkit) VS Code extension.**

Brings ok-script language keys, OCR fixes, templates, effects and tasks into your IDE.

[![JetBrains Marketplace](https://img.shields.io/badge/JetBrains%20Marketplace-OK%20Script%20Toolkit-000000?logo=jetbrains&logoColor=white)](https://plugins.jetbrains.com/plugin/34091-ok-script-toolkit)
[![Downloads](https://img.shields.io/jetbrains/plugin/d/34091)](https://plugins.jetbrains.com/plugin/34091-ok-script-toolkit)
[![Version](https://img.shields.io/badge/version-1.29.0-blue)](gradle.properties)
[![Platform](https://img.shields.io/badge/Platform-2025.1%2B-000000?logo=jetbrains&logoColor=white)](gradle.properties)
[![Kotlin](https://img.shields.io/badge/Kotlin-JDK%2021-7F52FF?logo=kotlin&logoColor=white)](build.gradle.kts)
[![License](https://img.shields.io/badge/license-MIT-green)](LICENSE)
[![Ask DeepWiki](https://deepwiki.com/badge.svg)](https://deepwiki.com/AliceJump/ok-script-toolkit-jetbrains)

[Install](#install) · [Features](#features) · [Build](#build) · [Releases](#releases) · [Development](#agent-skills)

</div>
---

This repository is the JetBrains Platform/PyCharm port of the VS Code extension in
the repository root. Both editions share the same data sources and configuration
model, so an ok-script project behaves the same way in either IDE.

<!-- HERO: JetBrains-edition demo GIF. Suggested 900px wide, single file < 5MB.
     Do NOT reuse the parent repo's screenshots/ — those record the VS Code
     edition (webview UI), which looks nothing like this Swing-based plugin.
     Record a fresh one from the sandbox IDE to enable this block. -->
<!-- Suggested file: screenshots/hero.gif -->
<!--
<p align="center">
  <img src="screenshots/hero.gif" alt="ok-script Toolkit for JetBrains demo" width="900">
</p>
-->

## Install

Install **ok-script Toolkit** from JetBrains Marketplace:

- **In your IDE** — <kbd>Settings</kbd> → <kbd>Plugins</kbd> → <kbd>Marketplace</kbd>, then search for `ok-script Toolkit`.
- **On the web** — open the [plugin page](https://plugins.jetbrains.com/plugin/34091-ok-script-toolkit) and use **Install to IDE**.

Requires platform **2025.1** or newer, and a Python-capable IDE — PyCharm, or IntelliJ IDEA Ultimate with the Python plugin.

To build the plugin from source instead, see [Build](#build).

## Features
### Editing assistance
<!-- Demo GIF: code hints. Show self.lang inline hints + hover locale table. Width 900.
     Record from the JetBrains sandbox IDE — the parent repo's GIFs are VS Code. -->
<!-- Suggested file: screenshots/code-hints.gif -->
<!--
<p align="center">
  <img src="screenshots/code-hints.gif" alt="self.lang completion and locale hover" width="900">
</p>
-->

| Feature | Description |
|---|---|
| `self.lang` completion | Completion and quick documentation for `self.lang.<module>.<key>` — a full per-locale table on hover, plus inline value hints with tooltips |
| OCR `match` | Completion and documentation from `ocr.po`, plus inline translation hints rendered after the call |
| Template completion | `fL` / `FeatureList` completion with pinned priority and quick documentation showing cropped previews |
| Effect IDs | `EffectType.XXX` and JSON/Python effect-ID completion (grouped by category), documentation, and inline description hints |

### Tool windows

- **Box resources and gallery** — edit COCO boxes with the shared annotation editor, generate boxes from templates, and publish explicitly. Runtime galleries provide cropped previews, source navigation, and insertion/copy of `self.pos` expressions. Business projects own game loading. See [feature parity](https://github.com/AliceJump/ok-script-toolkit/blob/main/docs/feature-parity.en.md) for both hosts.
<!-- Demo GIF: tool windows. Show the template gallery + temp shots area. Width 900.
     Record from the JetBrains sandbox IDE — the parent repo's GIFs are VS Code. -->
<!-- Suggested file: screenshots/tool-windows.gif -->
<!--
<p align="center">
  <img src="screenshots/tool-windows.gif" alt="Template gallery and temp shots tool windows" width="900">
</p>
-->

- **Resource preview** — visible Template / Rect / Point mode buttons; single-click insert and double-click copy, with persistent bottom-right insert/copy/source buttons. Side and wide previews share a responsive grid, search, counts and loading states.
- **Annotation management** — import, capture, search and publish; single-click source cards open the editor, while bottom-right buttons view sources, swap Template annotations or delete images. Swap targets use thumbnails with proportional scaling confirmation; deletion clears all three authoring sources.
- **Task launcher** — schema-driven parameter forms (grouped by `configGroups`),
  per-task overrides with auto-save and live push into the running executor, and a
  single long-lived executor process: one connection, then the framework's own
  `TaskExecutor` loop polls every enabled trigger task in rotation. Trigger tasks
  are toggled on/off with a checkbox (enqueued / polling), one-time tasks are
  enqueued to run once, plus stop-current-task / close-executor / pause / resume
  and a live output console.
- **Global config takeover & health** — parses the target project's global config
  groups (visible groups of the ok framework's GlobalConfig) and persists parameter
  snapshots; the idle-state run center lists each group (hover for a read-only
  summary). Changes are pushed live to the running executor (`gparams`), and the
  full snapshot is injected as `OK_TOOLKIT_GCONFIG` at executor launch. A health
  bar reflects executor state in real time (current task / execution queue /
  trigger polling / paused), and task rows reveal a read-only summary on hover.
- **Temp shots** — a scratch area for at most 10 recent screenshots. Paste a
  clipboard image, capture the game window, or drop/paste image files. The stage
  shows the selected shot or cycles all of them every 0.1s; box-select copies
  normalized `x,y,tox,toy` coordinates to the clipboard, and thumbnails can be
  dragged onto the asset manager (or sent from the context menu) to import into
  `ok_templates`. The coordinate box stays on the canvas afterwards with 8 resize
  handles and can be dragged around — each create or adjustment re-copies the
  coordinates; it is never written to COCO, and clicking outside the box (or
  leaving the mode) clears it.
- **Toolbox** (inside the task launcher, and the entry point for the character
  manager — a full-width button sits on top of the toolbox, exactly like the
  `toolboxOpenCharacterManager` button in the VS Code toolbox view): connect or
  disconnect the game window (`connect_game.py`, auto-starts the game and reuses
  the connection for every task via `configs/devices.json`), and a debug-overlay
  toggle that is adopted by launched tasks, toggled live on running tasks, and
  backed by a persistent overlay host (`overlay_host.py`) for Alt+Right-click
  coordinate picking.

### Split template export

Publishing Template resources offers **Split (recommended)** and **Packed COCO (legacy)**. Split writes one PNG per feature to the selected target's `templates/` directory, for example `assets/templates/confirm_1920x1080_100_200.png`. The filename preserves the feature name, original image dimensions and top-left coordinates; the PNG supplies the crop dimensions. This matches ok-script's `generate_templates` / `read_feature_crops` format without JSON sidecars.

Original images and working annotations remain in `ok_templates/`. Source navigation checks current authoring COCO against the actual original dimensions, encoded position and crop size, and requires a complete image decode, even when only one named candidate remains. Repeated reads of the same record in one physical authoring COCO through path aliases or hard links count as one source; independent annotation records remain distinct even when their original or rounded boxes match; ambiguous or mismatched candidates are not opened. After changing a source box, export again to update its runtime template, or continue editing directly from annotation management. An annotation belonging to another authoring COCO opens its original in the IDE image viewer, even if the main project references that same image; open the annotation’s owning project to edit it.

Split navigation focuses the source annotation by ID, keeping boxes with the same name on one original distinct. If that annotation no longer exists, the editor does not fall back to the first box with the same name.

Reverse lookup resolves the unique matching annotation in the current authoring COCO. Native Split does not record export-time COCO identity or a historical annotation ID. After an original annotation is deleted, a later entry with the same name, dimensions, and geometry can become the match. Preserve the corresponding version of the originals and authoring COCO when historical provenance matters, and export again after changing sources.

Previews, completion and hover support `assets/templates`, `ok_tasks/assets/templates` and `template_matching.template_folder` in `config.py`. Explicit `None` or an empty string disables the main Split source. As in the framework, every ordinary file in a Split directory must be valid, including hidden files, and images must decode fully. Invalid sources produce a diagnostic and their Split templates are not loaded; a corrupt image cannot override an available same-name COCO template.

An omitted `template_folder` still uses the default directory. A variable or expression that cannot be resolved statically makes the source unknown, without assuming the default or treating it as explicitly disabled. The IDE preserves known COCO, custom-script, and window information and suggests a literal path or a supported static path expression. An unknown source blocks main-project Split, Packed, enum generation, and combined position publication; standalone Split into the fixed custom directory remains available without an enum.

Publishing reads runtime configuration first. A failed probe, disabled main Split source or main path that does not resolve to the same physical output directory returns Split publishing to destination selection, where the fixed `ok_tasks/assets` target remains available without an enum when configuration is unknown. Links to the same directory are accepted. The destination picker can also return to the format choice while preserving entered enum settings. Configuration is not rewritten and arbitrary configured paths are not written. Unknown main configuration blocks Packed COCO for every target until the interpreter or configuration is fixed. Packed publication is also blocked if an active Split source overlaps its replaced `images` or `coco_annotations.json` paths. When these paths do not overlap and the active Split source contains valid templates, a precedence warning offers to continue or cancel. A known invalid Split source must be repaired instead of being treated as absent.

Images and enums are validated and staged before committing; cancellation is observed before the commit phase. A failed commit attempts to restore the old output and retains captured new files, including later writes through open handles. The error reports the restoration outcome and retained locations. If rollback also fails, some new output may remain; use the reported backups for recovery. Successful Split exports remove stale Split PNGs while preserving other subdirectories. Unknown files block Split export, and enum files must stay outside the Split and authoring directories. When publishing Split, existing packed COCO images and annotations are retained.

Packed publication must preserve intermediate links used by runtime sources and enums. If Java cannot inspect intermediate targets of a directory reparse chain, such as a Windows junction, the affected enum write, Packed export, or combined Position publication stops. Use actual source and output paths, or reopen the project from its actual directory. Standalone Split export still supports an output-directory junction; publish templates separately when retaining that layout. See the complete [template export and source navigation rules](https://github.com/AliceJump/ok-script-toolkit/blob/a9fd1db7f5ea3710e5528c3ab741a8077421c7f5/docs/template-export.en.md).

Split export and source navigation currently reject JPEG EXIF orientations 2–8 to avoid using geometry different from the framework’s default `cv2.imread`. Rotate and save the source as PNG, then check its annotations. Combined publication reserves template resources before the first position write and prevents position JSON/Python files from entering active Split directories.

### Editors
<!-- Demo GIF: character manager tab. Show the four tabs and filtering. Width 900.
     Record from the JetBrains sandbox IDE — the parent repo's GIFs are VS Code. -->
<!-- Suggested file: screenshots/character-manager.gif -->
<!--
<p align="center">
  <img src="screenshots/character-manager.gif" alt="Character manager editor tab" width="900">
</p>
-->

- **Annotation editor** — one editor tab for Template / Rect / Point, saving completed edits immediately. Numeric editing, visibility, multi-selection, delete mode, undo/redo, clipboard, arrow nudging and image navigation use configurable shortcuts. Coords mode (`C`) copies normalized coordinates with movement and eight resize handles. Failed saves expose retry and preserve a recoverable draft.
- **Character manager** — opened as a full editor tab rather than a tool window,
  so it gets the same room as the VS Code `ViewColumn.One` webview. It is carried
  by a non-physical `CharacterManagerFile` plus a `FileEditorProvider` with
  `FileEditorPolicy.HIDE_DEFAULT_EDITOR`. Four tabs — characters / effects /
  locales / issues — with star, element, profession, skill-type, has-enhancements
  and has-issues filters, an effect usage filter (used / unused / undefined),
  skill and enhancement CRUD, effect and category insertion into
  `src/data/effects.py`, and double-click jump-to-source for issues and effects.

### Miscellaneous
- Project convention file: `ok-script-toolkit.json` in the **debugged project's** root
  (**read-only** — the plugin never writes it) can declare team conventions such as the
  templates directory, the label enum path/class/aliases, i18n (language/PO directories and
  the gettext toggle), character data locations, and the effects definition file, so nobody
  has to configure
  them by hand. Precedence is **my settings > project convention file > built-in default**:
  the project file is the team's out-of-the-box default, and anything you changed yourself wins.
- **Project Convention vs My Settings** (Tools menu): lists the settings that take part in
  the precedence chain and shows **which layer each effective value comes from** (my settings /
  project convention / built-in default). Rows you have overridden carry a Revert button that
  drops your override. It exists because that precedence has a side effect — once you change
  something yourself, the project's declaration is permanently shadowed for you, silently.
- Project settings for paths, locale, aliases, and feature toggles.
- UI localized in `en`, `zh_CN`, `zh_TW`, `ja`, `ko`, and `es`.

## Build

Build from a checkout of the parent `ok-script-toolkit` repository with this submodule
initialized. The shared `python/` scripts must be in the parent directory. If this
repository was checked out on its own, obtain the parent repository's `python/`
directory and pass `-PpythonScriptsDir=/absolute/path/to/ok-script-toolkit/python`.
`buildPlugin` fails when those scripts are missing so it cannot produce an unusable ZIP.

Use the bundled wrapper from this directory:

```bash
# Windows
gradlew.bat buildPlugin

# macOS / Linux
./gradlew buildPlugin
```

The plugin ZIP is written to `build/distributions/`.

The build targets the **JDK 21 toolchain** (matching CI and the IntelliJ 2025.1
runtime). If no matching JDK is installed locally it is provisioned automatically
via the foojay resolver. To reuse a local PyCharm installation instead of
downloading the SDK, pass `-PplatformLocalPath=/absolute/path/to/PyCharm` (must
contain `product-info.json`).

## Releases
> [!IMPORTANT]
> The repository root project is the single release coordinator. The version in
> this repository must match the parent `package.json`, and only a new `vX.Y.Z`
> tag pushed to `AliceJump/ok-script-toolkit` publishes both the VS Code and
> JetBrains distributions. This repository's own CI validates source changes but
> **does not publish releases**.

## Agent skills

Development conventions live in `agents/skills/`:

- [`jetbrains-toolwindow-icons`](agents/skills/jetbrains-toolwindow-icons/SKILL.md)
  — new UI tool-window icon spec (four-variant naming, sizes, palette colors,
  tinting mechanics).

---

<div align="center">

**Related**

[Main repository](https://github.com/AliceJump/ok-script-toolkit) · [Development guide](https://github.com/AliceJump/ok-script-toolkit/blob/main/DEVELOPMENT.en.md) · [Release process](https://github.com/AliceJump/ok-script-toolkit/blob/main/RELEASING.en.md)

</div>
