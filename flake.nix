{
  description = "Luna Tracker: local CLI, USB diagnostics and optional Android tools";
  inputs.nixpkgs.url = "https://channels.nixos.org/nixos-26.11/nixexprs.tar.xz";

  outputs =
    { self, nixpkgs }:
    let
      inherit (nixpkgs) lib;
      eachSystem = lib.genAttrs [
        "x86_64-linux"
        "aarch64-linux"
      ];
      # The installed CLI needs neither the standalone map builders nor the tests.
      stationFiles = lib.fileset.unions [
        ./tools/station.py
        ./tools/probe.py
        ./tools/pair.py
        ./tools/monitor.py
        ./tools/usb_setup.py
        ./android/delivery.py
        ./nix/usb/luna.rules.in
      ];
      tests = lib.fileset.fileFilter (f: f.hasExt "py" && lib.hasPrefix "test_" f.name) ./tools;
      source = lib.fileset.toSource {
        root = ./.;
        fileset = stationFiles;
      };
      testSource = lib.fileset.toSource {
        root = ./.;
        fileset = lib.fileset.union stationFiles tests;
      };
      # Optional SDK packages share one license, but only the emulator needs an OS image.
      sdkAccepted = builtins.getEnv "NIXPKGS_ACCEPT_ANDROID_SDK_LICENSE" == "1";
      androidPkgs = import nixpkgs {
        system = "x86_64-linux";
        overlays = [ ];
        config = {
          allowUnfree = true;
          android_sdk.accept_license = sdkAccepted;
        };
      };
      sdkArgs = {
        platformVersions = [ "36" ];
        buildToolsVersions = [ "36.0.0" ];
        includeCmake = false;
        toolsVersion = null;
      };
      emulatorSdk = androidPkgs.androidenv.composeAndroidPackages (
        sdkArgs
        // {
          includeEmulator = true;
          includeSystemImages = true;
          systemImageTypes = [ "default" ];
          abiVersions = [ "x86_64" ];
        }
      );
      androidTools =
        let
          pkgs = androidPkgs;
          sdk = pkgs.androidenv.composeAndroidPackages sdkArgs;
        in
        pkgs.runCommand "luna-android" { } ''
          mkdir -p "$out"
          ln -s ${pkgs.jdk17.home} "$out/jdk"
          ln -s ${sdk.androidsdk}/libexec/android-sdk "$out/sdk"
          "$out/jdk/bin/javac" -version
          # Even `adb version` creates ~/.android. Nix's default HOME is not writable.
          HOME="$TMPDIR" "$out/sdk/platform-tools/adb" version
          "$out/sdk/build-tools/36.0.0/aapt2" version
          test -s "$out/sdk/platforms/android-36/android.jar"
        '';
      stations = eachSystem (
        system:
        let
          pkgs = nixpkgs.legacyPackages.${system};
          python = pkgs.python3.withPackages (p: [
            p.pyserial
            p.pyudev
          ]);
          luna = pkgs.callPackage ./nix/packages/luna-cli.nix { inherit python source; };
        in
        {
          inherit luna;
          shell = pkgs.callPackage ./nix/shells {
            inherit luna python;
            flake = self.outPath;
          };
          checks = {
            diagnostics = pkgs.runCommand "test-diagnostics" { } ''
              cd ${testSource}/tools
              ${python}/bin/python -B -m unittest discover
              ${luna}/bin/luna --help >/dev/null
              ${luna}/bin/luna status --offline --json >/dev/null
              ${luna}/bin/luna setup android --help >/dev/null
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
      packages = eachSystem (
        system:
        {
          default = stations.${system}.luna;
          luna-cli = stations.${system}.luna;
        }
        // lib.optionalAttrs (system == "x86_64-linux" && sdkAccepted) {
          luna-android = androidTools;
          luna-emulator = emulatorSdk.androidsdk;
        }
      );
      apps = eachSystem (system: {
        default = {
          type = "app";
          program = "${stations.${system}.luna}/bin/luna";
          meta.description = "Luna Setup Station";
        };
      });
      devShells = eachSystem (system: {
        default = stations.${system}.shell;
        link =
          let
            pkgs = nixpkgs.legacyPackages.${system};
          in
          pkgs.mkShell {
            packages = [
              pkgs.cmake
              pkgs.ninja
              pkgs.mbedtls
            ];
          };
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
