{
  description = "Luna Setup Station: USB diagnostics, two-radio commissioning and tracking tests";
  inputs.nixpkgs.url = "https://channels.nixos.org/nixos-26.11/nixexprs.tar.xz";

  outputs =
    { self, nixpkgs }:
    let
      inherit (nixpkgs) lib;
      eachSystem = lib.genAttrs [
        "x86_64-linux"
        "aarch64-linux"
      ];
      source = lib.fileset.toSource {
        root = ./.;
        fileset = lib.fileset.unions [
          (lib.fileset.fileFilter (f: f.hasExt "py") ./tools)
          ./docs/luna-lab.html
          ./nix/usb/luna.rules.in
        ];
      };
      stations = eachSystem (
        system:
        let
          pkgs = nixpkgs.legacyPackages.${system};
          python = pkgs.python3.withPackages (p: [
            p.meshtastic
            p.pyudev
          ]);
          luna = pkgs.callPackage ./nix/packages/luna-cli.nix { inherit python source; };
        in
        {
          inherit luna;
          shell = pkgs.callPackage ./nix/shells { inherit luna python; };
          checks = {
            diagnostics = pkgs.runCommand "test-diagnostics" { } ''
              cd ${source}/tools
              ${python}/bin/python -B -m unittest discover
              ${luna}/bin/luna --help >/dev/null
              ${luna}/bin/luna status --offline --json >/dev/null
              ${luna}/bin/luna preview --profile walk --json >/dev/null
              touch "$out"
            '';
            usb = import ./nix/check-usb.nix {
              inherit
                pkgs
                nixpkgs
                python
                source
                ;
            };
          };
        }
      );
    in
    {
      packages = eachSystem (system: {
        default = stations.${system}.luna;
        luna-cli = stations.${system}.luna;
      });
      apps = eachSystem (system: {
        default = {
          type = "app";
          program = "${stations.${system}.luna}/bin/luna";
          meta.description = "Luna Setup Station";
        };
      });
      devShells = eachSystem (system: {
        default = stations.${system}.shell;
      });
      checks = eachSystem (system: stations.${system}.checks);
      nixosModules.usb = import ./nix/usb;
      nixosModules.default =
        { config, pkgs, ... }:
        {
          imports = [ self.nixosModules.usb ];
          environment.systemPackages = lib.mkIf config.hardware.luna.enable [
            self.packages.${pkgs.stdenv.hostPlatform.system}.luna-cli
          ];
        };
    };
}
