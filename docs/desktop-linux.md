# t2c desktop on Linux

Every release attaches a `.deb` for Linux x64. On Arch Linux and its derivatives (CachyOS,
EndeavourOS, Manjaro), install the `t2c-desktop-bin` package instead. It repackages that `.deb` with
a menu entry that "Open with" can hand files to, an icon, a `t2c` command and a dependency on
ffmpeg, and pacman updates it with the rest of the system.

## pacman repository (recommended)

Each published release adds its package to the `t2c` repository, which is hosted as assets on this
repository's [`pacman-repo` release](https://github.com/yschimke/t2c/releases/tag/pacman-repo). Add
it to `/etc/pacman.conf` once:

```ini
[t2c]
SigLevel = Optional TrustAll
Server = https://github.com/yschimke/t2c/releases/download/pacman-repo
```

Then:

```bash
sudo pacman -Syu t2c-desktop-bin
```

From then on, `sudo pacman -Syu` installs each new release.

The packages are not GPG-signed, so `SigLevel = Optional TrustAll` is needed. What you get is
whatever this repository's release workflow uploaded, fetched over HTTPS from GitHub. That's the
same trust as downloading the `.deb` by hand.

## AUR

`t2c-desktop-bin` is also set up to publish to the AUR for `paru`/`yay` users. It is off until
the repository is configured for it: [`arch-packages.yml`](../.github/workflows/arch-packages.yml)
says how to switch it on.

## Build it yourself

```bash
cd packaging/aur/t2c-desktop-bin
makepkg -si
```

This builds the version named in the checked-in PKGBUILD, which skips its checksums. CI updates
`pkgver` and the checksums for each release but doesn't commit them.

## Other distributions

Install the `.deb` from the [latest release](https://github.com/yschimke/t2c/releases/latest) on
Debian or Ubuntu (`sudo apt install ffmpeg ./t2c-*-linux-x64.deb`). It doesn't update itself, and
doesn't depend on ffmpeg, so install that too.
