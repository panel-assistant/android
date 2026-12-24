# Profile editor toolchain

This directory builds the CodeMirror runtime behind the profile editor in Panel Assistant's Home Assistant integration, which copies `app/src/main/assets/vendor/profile-editor/` from this repository with its `frontend/sync-widgets.mjs`. The panel app no longer has a profile editor: Gradle leaves the directory out of the APK and never runs npm.

## Rebuild and verify

Use Node.js 22.23.2 and npm 10.9.8. The direct dependencies are exact pins and `package-lock.json` records registry URLs plus sha512 integrity for the complete dependency graph. The supported clean install deliberately disables package lifecycle scripts; esbuild loads its integrity-locked platform package directly, and the verification step executes esbuild so an unsupported or incomplete installation fails closed.

```bash
cd tools/profile-editor
npm ci --ignore-scripts --audit=false --fund=false
npm run build
npm run check
npm test
```

`npm run check` validates direct pins, every lockfile package integrity, the exact runtime package inventory in `NOTICE.txt`, the collected upstream MIT copyright notices in `LICENSE.txt`, and a byte-for-byte rebuild of the committed browser bundle. When dependencies change, review the new lockfile graph and upstream license files before rebuilding and committing `package.json`, `package-lock.json`, `LICENSE.txt`, `NOTICE.txt`, and `codemirror.js` together.
