{
  mkShellNoCC,
  luna,
  python,
  picocom,
}:
mkShellNoCC {
  packages = [
    luna
    python
    picocom
  ];
}
