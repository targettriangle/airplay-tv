# Local changes to UxPlay's lib/

This is UxPlay's `lib/` directory at the commit in `UPSTREAM` (GPLv3, see `LICENSE`).
The app's CMake builds it, so `dns_sd/` and UxPlay's own CMake files were removed. One
code change:

- `mdnsd/dnssd_mdnsd.c`: when `gethostname()` returns `localhost` (it always does on
  Android), advertise `<receiver name>.local` as the host instead.
