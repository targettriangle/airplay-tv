# Local changes to UxPlay's lib/

This is UxPlay's `lib/` directory at the commit in `UPSTREAM` (GPLv3, see `LICENSE`),
with `dns_sd/` and the CMake files removed (the app's CMake builds it), plus:

- `mdnsd/dnssd_mdnsd.c`: when `gethostname()` gives `localhost` (always, on Android),
  advertise `<receiver name>.local` as the host instead.
