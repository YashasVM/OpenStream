# Store packages

Files for listing OpenStream on Flathub and F-Droid. Nothing has been submitted, and neither build has been run in the store's own build system yet.

Submit them only after the matching GitHub release exists.

## Flathub: OBS plugin

`flatpak/` holds the add-on for the OBS Studio Flatpak. Test it on Linux before submitting:

```bash
flatpak-builder --user --install --force-clean build packaging/flatpak/com.obsproject.Studio.Plugin.OpenStream.yaml
flatpak run com.obsproject.Studio
```

Flathub also wants the commit next to the tag. Add it once the tag exists.

## F-Droid: Android app

`fdroid/dev.openstream.app.yml` goes into the `metadata` folder of [fdroiddata](https://gitlab.com/fdroid/fdroiddata). Test it there with `fdroid lint` and `fdroid build`.

- F-Droid does not accept prebuilt libraries, so the recipe deletes the checked-in `libsrt.a` files and rebuilds them with `tools/build_android_srt.sh`.
- F-Droid signs the app with its own key. People moving between the GitHub and F-Droid versions must uninstall first.
- The app turns off its own update check when a store installed it.
