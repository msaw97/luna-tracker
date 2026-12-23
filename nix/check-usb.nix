# Exercise the NixOS module with synthetic sockets. Linux hosts use the same template.
{
  pkgs,
  nixpkgs,
  python,
  source,
}:
let
  machine = nixpkgs.lib.nixosSystem {
    system = pkgs.stdenv.hostPlatform.system;
    modules = [
      ./usb
      {
        system.stateVersion = "26.11";
        hardware.luna = {
          enable = true;
          trackerPath = "pci-0000:01:00.0-usb-0:1:1.0";
          receiverPath = "platform-usb-0:2.3:1.0";
        };
      }
    ];
  };
  rules = nixpkgs.lib.filter (line: nixpkgs.lib.hasInfix ''SYMLINK+="luna-'' line) (
    nixpkgs.lib.splitString "\n" machine.config.services.udev.extraRules
  );
  expected = pkgs.writeText "luna-module.rules" (nixpkgs.lib.concatLines rules);
in
assert machine.config.users.groups ? luna;
pkgs.runCommand "test-luna-usb-rules" { } ''
  cd ${source}/tools
  ${python}/bin/python -B -c 'from usb_setup import render; print(render("pci-0000:01:00.0-usb-0:1:1.0", "platform-usb-0:2.3:1.0"), end="")' > "$TMPDIR/99-luna.rules"
  grep -v '^#' "$TMPDIR/99-luna.rules" | diff -u ${expected} -
  ${pkgs.systemd}/bin/udevadm verify --resolve-names=never "$TMPDIR/99-luna.rules"
  touch "$out"
''
