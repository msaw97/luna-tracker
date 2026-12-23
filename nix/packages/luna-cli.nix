{
  writeShellApplication,
  python,
  source,
}:
writeShellApplication {
  name = "luna";
  text = ''
    exec ${python}/bin/python -BEs ${source}/tools/station.py "$@"
  '';
  meta = {
    description = "USB diagnostics and supervised provisioning for Luna Tracker";
    mainProgram = "luna";
    platforms = [
      "x86_64-linux"
      "aarch64-linux"
    ];
  };
}
