# Source provenance

- Base: https://github.com/schwabe/ics-openvpn
- Tag: `v0.7.69`
- Commit: `f669267e2547fddca04d0bc699739137085eb633`
- Original author and license notices are retained in the source and app.
- Native dependencies are Git submodules pinned in the repository index.
- MPAndroidChart: https://github.com/PhilJay/MPAndroidChart, tag `v3.1.0`,
  commit `0c2ac2d9cc169af2d5a8226d128fe90762f80a52`; Apache-2.0 license in that source tree.

Fork changes: application identity and icon, local proxy engine/tests, VPN-bound
proxy lifecycle and private settings API, proxy-only per-app routing, local proxy
screen, source-built chart dependency, build/CI instructions and environment setup.
The OpenVPN engines and their cryptographic libraries are used without changes.
