# Install the Setup Station on Linux

[← Documentation](../README.md#documentation) · [Nix](#nix-environment) · [Sockets](#identify-the-sockets) · [Linux](#linux-with-udev) · [NixOS](#nixos-module) · [Verification](#verify-access)

The Setup Station is a local CLI. Nix provides its dependencies. The host provides USB, the CDC ACM driver, udev and permissions. You can try the CLI without any boards or administrator access. The commands below do not commission radios.

## Nix environment

Use a current [Nix installation](https://nixos.org/download/#nix-install-linux) on `x86_64-linux` or `aarch64-linux`. Enable `nix-command` and `flakes` in Nix. If they are disabled, the following sets them for this terminal only:

```sh
export NIX_CONFIG="${NIX_CONFIG:-}
extra-experimental-features = nix-command flakes"
```

In a complete checkout, run:

```sh
nix run . -- status --offline
nix flake check
nix develop
```

The first command reports the runtime and expected firmware version. `--offline` skips USB; **Nix may still download dependencies** the first time. `nix flake check` tests the CLI and compares the rules generated on Linux with those from the NixOS module. The shell includes `luna`, Python with Meshtastic, pyserial and pyudev, and picocom. No `pip`, virtual environment or global Python packages are needed. Optional: review [.envrc](../.envrc) and run `direnv allow` instead of entering the shell manually.

| Task | Command from the repository root |
|---|---|
| Run once outside the shell | `nix run . -- devices` |
| Build without installing | `nix build .#luna-cli` then `./result/bin/luna --help` |
| Install the CLI into your user profile | `nix profile install .#luna-cli` |
| Run without any hardware | `luna status --offline` and `luna preview --profile walk` |

Keep [flake.lock](../flake.lock) with the sources. Nix uses Git-tracked files in a Git checkout. If developing with untracked files, use `nix run path:. -- status --offline`, `nix flake check path:.` and `nix develop path:.`. Keep device backups, private data and traces **outside** this tree: a path input may copy even ignored files to the Nix store. This environment does not flash firmware, build Android or generate maps.

## Identify the sockets

1. Follow the [hardware precautions](pairing.md#before-usb), including fitting both antennas before power. Close other serial clients.
2. Connect just the Transmitter. Run `luna devices`. Identify its socket by `ID_PATH`, not the serial device number. Add the Receiver and rerun `luna devices`. Label both sockets and boards. Neither enumeration nor rule generation opens a serial port.
3. Run `luna setup` for interactive selection, or pass **both** current ports as shown below. The examples assume the Transmitter is `/dev/ttyACM0` and the Receiver is `/dev/ttyACM1`. Substitute your own verified paths. The CLI will not guess from enumeration order.

Both installation methods use [the same template](../nix/usb/luna.rules.in). It matches only USB `2886:0059` on the two selected sockets. Aliases follow sockets, **not boards**. Recheck roles after changing cables, hubs or ports. No serial numbers, channel keys or coordinates are required. If the ports are already accessible, you may skip persistent aliases and pass `--tracker` and `--receiver` to each command.

## Linux with udev

Use this path on a non-NixOS host with systemd-udev. Run as your normal user. Generate a new file outside the repository and review both lines:

```sh
luna setup --tracker /dev/ttyACM0 --receiver /dev/ttyACM1 --output "$HOME/99-luna.rules"
cat "$HOME/99-luna.rules"
```

`setup` never overwrites a file, invokes `sudo` or changes the host. The default group is `luna`. Use an existing dedicated system group via `--group NAME` if preferred. Do not grant world access to serial ports.

**Administrator step, once per host.** The following example assumes a new `luna` group and a new rules file. If either exists, inspect it first. Skip group creation if the intended group already exists. Adapt account management to your distribution. Do not run `luna` as root.

```sh
sudo groupadd --system luna
sudo usermod -aG luna "$(id -un)"
sudo install -o root -g root -m 0644 "$HOME/99-luna.rules" /etc/udev/rules.d/99-luna.rules
sudo udevadm control --reload-rules
```

Log out and back in to pick up group membership. Reconnect both boards to the same sockets. To undo, remove only the rules file you installed, reload rules, reconnect and undo only the group membership you added.

## NixOS module

Do not install rules manually. The flake exports `nixosModules.default` (USB and CLI) and `nixosModules.usb` (only USB). The standalone [USB module](../nix/usb/default.nix) also works without importing the rest of the application. An example local input for the system flake is `inputs.luna.url = "path:/absolute/path/to/luna-tracker";`. Point it to a clean source tree. Add `luna` to the outputs arguments and include `luna.nixosModules.default` in your host's `modules` list. Keep the system's lock file and refresh the input deliberately after updates.

Generate the machine-specific module with the CLI from `nix develop`:

```sh
luna setup --format nixos --tracker /dev/ttyACM0 --receiver /dev/ttyACM1
```

Review and copy the printed settings into the host configuration. The result has this shape, with your actual two paths:

```nix
{
  hardware.luna = {
    enable = true;
    trackerPath = "pci-0000:01:00.0-usb-0:1:1.0";
    receiverPath = "platform-usb-0:2.3:1.0";
  };
  users.users.YOUR_USER.extraGroups = [ "luna" ];
}
```

Replace `YOUR_USER`. The module creates `luna` by default; `hardware.luna.group` may instead refer to an existing group in `users.groups`. Review and rebuild the system using your normal workflow. Log in again if group membership changed, then reconnect the boards. A sandboxed service needs its own explicit access to the two aliases; the module does not change service isolation.

## Verify access

```sh
luna devices
luna ports
luna status
luna inspect
```

`devices` lists recognized XIAOs even if the current process cannot open the ports. `ports` checks the two aliases and permissions without opening them. `status` checks the environment and opens each requested radio to read firmware and settings. `inspect` checks the pair together, without writing. Use `luna status tracker` for one board. A successful USB check is not an RF or GPS test.

- **No devices:** check data cables, normal firmware mode, CDC ACM support and host USB passthrough.
- **No `ID_PATH`:** run on the host with udev available. The generator refuses an unknown or duplicate socket.
- **Missing alias or denied access:** check group membership, reconnect to the original socket and review the [recovery guide](pairing.md#failure-and-recovery). Do not relax permissions on all serial devices.

[← Documentation](../README.md#documentation) · [Next: supervised pairing →](pairing.md#supervised-sequence)
