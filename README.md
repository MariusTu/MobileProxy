# Mobile Proxy

Turn an Android phone into a SOCKS5 proxy for your PC. The PC connects over Wi-Fi, and the traffic
goes out over the phone's **mobile data**.

> I couldn't find an open-source app that does this, so I made one. **The code was written by AI.**
> Please review the source before installing (an AI assistant can do it quickly). It's six short
> Kotlin files with no third-party libraries.

```
PC app ──► Wi-Fi ──► phone:1080 ──► mobile data ──► Internet
```

## Features

- Proxy traffic and DNS always go over mobile data, never Wi-Fi.
- Listens only on the phone's Wi-Fi IP, not on mobile data.
- Username/password and an allowed-client IP list.
- IPv4 only. Can't be used to reach your LAN.
- Nothing to install on the PC.

## Install

Android 8.0+. **[Download the APK](https://github.com/MariusTu/MobileProxy/releases/latest)**, open
it on the phone and allow installing from your browser when asked.

Or build it yourself with Android SDK and JDK 17+:

```powershell
.\gradlew.bat assembleRelease
adb install -r app\build\outputs\apk\release\app-release.apk
```

## Use

1. Turn on mobile data, and connect the phone to the same Wi-Fi as the PC.
2. Open **Mobile Proxy**. Note the password, and put your PC's IP in **Allowed clients**.
3. Tap **Start**. The app shows the proxy address, e.g. `192.168.1.201:1080`.
4. On the PC, set your app's proxy to **SOCKS5** with that address, username and password:

```powershell
curl.exe --socks5-hostname proxy:PASSWORD@192.168.1.201:1080 https://ifconfig.me
```

This should print your mobile IP. Use "remote DNS" / `--socks5-hostname` so DNS also goes through
the phone.

**Tips**
- Exempt the app from battery optimization (button in the app).
- Give the phone a fixed IP (DHCP reservation on the router, and "Use device MAC" on the phone).
- Browsers don't support SOCKS5 passwords. To use one, turn off **Require username/password**. This
  is only allowed when **Allowed clients** is set.

## Responsible use

Some carriers forbid tethering or reselling data. Check your plan. You are responsible for traffic
through your proxy.

## License

[MIT](LICENSE)
