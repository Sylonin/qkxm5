{ pkgs, config, ... }:

{
  # Kotlin + Jetpack Compose Android app, built with the system Gradle from this shell
  # (no committed Gradle wrapper jar) against the Android SDK devenv provisions below.
  android = {
    enable = true;
    platforms.version = [ "37" ];
    buildTools.version = [ "37.0.0" ];

    # This app only ever talks to real WF-1000XM5 hardware over Bluetooth RFCOMM, which the
    # emulator can't do, and it has no native code — skip the multi-gigabyte downloads.
    emulator.enable = false;
    systemImages.enable = false;
    ndk.enable = false;
    googleTVAddOns.enable = false;
    sources.enable = false;
  };

  # `languages.kotlin.enable` also pulls in nixpkgs' default `gradle` (currently 8.x), which
  # would shadow the one below on PATH and break the AGP 9.2 minimum-Gradle-version check, so
  # the Kotlin CLI/LSP and Gradle are listed explicitly here instead.
  # AGP 9.2.0 requires Gradle 9.4.1+; nixpkgs' default `gradle` alias currently tracks 8.x.
  packages = [
    pkgs.kotlin
    pkgs.kotlin-language-server
    pkgs.gradle_9
  ];

  languages.java = {
    enable = true;
    jdk.package = pkgs.jdk21;
  };

  claude.code = {
    enable = true; # required — mcpServers is nested under this, defaults to disabled
    mcpServers.devenv = {
      type = "stdio";
      command = "devenv";
      args = [ "mcp" ];
      env = {
        DEVENV_ROOT = config.devenv.root;
      };
    };
  };

  treefmt = {
    enable = true;
    config.programs = {
      # .kt / .kts
      ktfmt.enable = true;
      # devenv.nix
      nixfmt.enable = true;
      # devenv.yaml
      yamlfmt.enable = true;
      # gradle/libs.versions.toml
      taplo.enable = true;
      # README.md, AGENTS.md, skills; the plugin keeps SKILL.md YAML frontmatter, which plain
      # mdformat turns into a rule and a heading
      mdformat = {
        enable = true;
        plugins = ps: [ ps.mdformat-frontmatter ];
      };
      # Android manifest/res XML
      xmllint.enable = true;
    };
  };

  enterShell = ''
    echo "wf1000xm5-anc dev shell: JDK $(java -version 2>&1 | head -n1), $(gradle --version | grep Gradle)"
    echo "Build:   gradle assembleDebug"
    echo "Install: gradle installDebug   (device/adb must be reachable)"
  '';
}
