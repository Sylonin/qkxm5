{ pkgs, ... }:
{
  languages.rust.enable = true;
  packages = [
    pkgs.pkg-config
    pkgs.dbus
    pkgs.dbus.dev
  ];
}
