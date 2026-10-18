---
name: qkxm5-install-release-signed-debug-apk
description: "Install a qkxm5/wfanc (red.piper.wfanc) debug APK on the phone re-signed with the release keystore from GitLab CI variables"
---

# Install a qkxm5 debug APK signed with the release key

The phone has the release-signed app installed, so a debug-signed APK won't install over it. Re-sign the debug build with the release key so it installs without an uninstall.

1. Build: `devenv shell -- gradle -q testDebugUnitTest lintDebug assembleDebug`.
2. Put the key files in a temp directory with mode 0700 (Python `tempfile.mkdtemp`). Delete the directory in a `finally` block. Never commit the key or leave it on disk.
3. Fetch the variables. The git remote `gl` is the project's GitLab host:
   `GITLAB_HOST=<gitlab-host> glab variable get <NAME> -R syl/qkxm5` for ANDROID_KEYSTORE_BASE64 (base64-decode it to release.jks), ANDROID_KEYSTORE_PASSWORD (write it to a file for `--ks-pass file:`) and ANDROID_KEYSTORE_ALIAS (pass it through an environment variable, never on the command line).
   - If the token has expired (`invalid_token`), ask the user to run `glab auth login --hostname <gitlab-host>`.
4. Sign inside devenv. apksigner is not on PATH and needs java (without the PATH export it can't find java):
   `devenv shell -- bash -c 'export PATH="$JAVA_HOME/bin:$PATH"; AS=$(ls -d $ANDROID_HOME/build-tools/*/apksigner | tail -1); $AS sign --ks $D/release.jks --ks-pass file:$D/pw --ks-key-alias "$ALIAS" --out $D/signed.apk app/build/outputs/apk/debug/app-debug.apk'`
5. `adb install -r $D/signed.apk`. Success over the existing install means the signatures match; a signature-mismatch error means the wrong key.
6. Delete the temp directory.

## Checks after install
- If custom tap actions are enabled, `TapActionBootReceiver` restarts `TapActionService` on MY_PACKAGE_REPLACED. Check with `adb shell dumpsys activity services red.piper.wfanc`.
- Notification flags: `adb shell dumpsys notification --noredact`. For active notifications only, filter to the section from `Notification List:` up to the archive or history section.
