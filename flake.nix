{
  description = "Luna Tracker: local hardware diagnostics and two-radio commissioning";
  inputs.nixpkgs.url = "https://channels.nixos.org/nixos-26.11/nixexprs.tar.xz";

  outputs =
    { nixpkgs, ... }:
    let
      system = "x86_64-linux";
      pkgs = nixpkgs.legacyPackages.${system};
      python = pkgs.python3.withPackages (p: [ p.meshtastic ]);
    in
    {
      devShells.${system}.default = pkgs.mkShellNoCC {
        packages = [
          python
          pkgs.picocom
        ];
      };
      checks.${system}.diagnostics = pkgs.runCommand "test-diagnostics" { } ''
        cd ${./tools}
        ${python}/bin/python -B -m unittest discover
        touch "$out"
      '';
    };
}
