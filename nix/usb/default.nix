# Standalone USB module: no dependency on the application or a particular host.
{ config, lib, ... }:
let
  cfg = config.hardware.luna;
  socket =
    role:
    lib.mkOption {
      type = lib.types.strMatching "[A-Za-z0-9][A-Za-z0-9_.:-]*";
      description = "Exact udev ID_PATH of the ${role} socket, reported by luna devices.";
    };
in
{
  options.hardware.luna = {
    enable = lib.mkEnableOption "USB aliases for a Luna Setup Station";
    trackerPath = socket "Transmitter";
    receiverPath = socket "Receiver";
    group = lib.mkOption {
      type = lib.types.strMatching "[A-Za-z_][A-Za-z0-9_-]{0,30}";
      default = "luna";
      description = "Group allowed to operate the two radios. A custom group must exist.";
    };
  };

  config = lib.mkIf cfg.enable {
    users.groups.luna = lib.mkIf (cfg.group == "luna") { };
    assertions = [
      {
        assertion = cfg.trackerPath != cfg.receiverPath;
        message = "Luna requires two distinct physical USB sockets.";
      }
      {
        assertion = builtins.hasAttr cfg.group config.users.groups;
        message = "Define the selected Luna group in users.groups.";
      }
    ];
    services.udev.extraRules =
      builtins.replaceStrings
        [ "@tracker@" "@receiver@" "@group@" ]
        [ cfg.trackerPath cfg.receiverPath cfg.group ]
        (builtins.readFile ./luna.rules.in);
  };
}
