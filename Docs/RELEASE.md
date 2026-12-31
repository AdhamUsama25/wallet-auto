# Release build and signing key

How to make the APK for your phone. All commands are for PowerShell, in the project folder, in the same window. They use the Android SDK and the JDK in `Android\Sdk` and `Android\jdk-21` of your user folder.

> **The key is the identity of the app.** Android installs an update only if it has the same key as the installed app. If you lose the key file or its password, no later version can update the app: you must uninstall it, which deletes its cards, settings and token. Nobody can make the same key again.

## 1. Create the key (once)

The key is kept outside the project, in the folder `Keys` of your user folder.

```powershell
New-Item -ItemType Directory -Force "$env:USERPROFILE\Keys"
```

Choose a new password with at least 16 letters and digits, and save it in your password manager first. Use no spaces and no `\`: the properties file would read them differently. The next command asks for it twice and shows nothing while you type. Never write the password in a command.

```powershell
& "$env:USERPROFILE\Android\jdk-21\bin\keytool.exe" -genkeypair -keystore "$env:USERPROFILE\Keys\wallet-auto.jks" -alias wallet-auto -keyalg RSA -keysize 4096 -validity 10000 -dname "CN=Wallet Auto"
```

## 2. Tell the build where the key is (once)

This makes `keystore.properties` in the project folder and opens it. Type the password after `password=`, save and close.

```powershell
Set-Content keystore.properties -Encoding ascii -Value "storeFile=$($env:USERPROFILE -replace '\\', '/')/Keys/wallet-auto.jks", "keyAlias=wallet-auto", "password="
```

```powershell
notepad keystore.properties
```

Git ignores this file. This command must print `keystore.properties`:

```powershell
git check-ignore keystore.properties
```

## 3. Back up the key (once, before the first installation)

1. Copy `Keys\wallet-auto.jks` to two places that are not on this PC and not in the project, such as a USB stick and a private cloud folder.
2. Keep the password in two places too, such as your password manager and a paper at home. Do not put it next to the key file.
3. Check each copy. Both commands must print the same value (change `E:\wallet-auto.jks` to the path of the copy):

```powershell
(Get-FileHash "$env:USERPROFILE\Keys\wallet-auto.jks").Hash
```

```powershell
(Get-FileHash "E:\wallet-auto.jks").Hash
```

## 4. Build and check the APK

```powershell
$env:JAVA_HOME = "$env:USERPROFILE\Android\jdk-21"
```

```powershell
.\gradlew.bat assembleRelease
```

The result is `app\build\outputs\apk\release\app-release.apk`. If the name ends in `-unsigned.apk`, there is no `keystore.properties` in the project folder. Check the signature:

```powershell
& "$env:USERPROFILE\Android\Sdk\build-tools\36.1.0\apksigner.bat" verify --print-certs app\build\outputs\apk\release\app-release.apk
```

It must show `CN=Wallet Auto`. Write the line with `SHA-256` down next to the password. It is not a secret, and it must be the same for every later version.

## 5. Install it

### The first time, over a test build

The APKs you have tested so far (`wallet-auto-*.apk`) have the debug key of this PC, so Android refuses to update them with this one. You have to uninstall the test build. **That deletes the app's cards, links, rules, fee types, settings and token.** Records that are already in Wallet stay.

1. Answer every card in Review, and wait until "Not recorded" is empty.
2. Note your links, rules and fee types. The app cannot export them yet. Have the Wallet token ready.
3. Uninstall the test build, then install the APK as below.
4. Go through the setup. **Leave the import start date as it is.** The app no longer knows which messages you have answered, so an earlier date brings them back as new cards, and accepting those would record them twice.

### Every time

Connect the phone with USB debugging on:

```powershell
& "$env:USERPROFILE\Android\Sdk\platform-tools\adb.exe" install -r app\build\outputs\apk\release\app-release.apk
```

You can also copy the APK to the phone and open it there. Android may then block the message permission. The setup shows the steps to allow it.

For an update, never uninstall first: an update over the installed app keeps everything.

## Later versions

In `app/build.gradle.kts`, before every APK that you install:

- `versionCode`: add 1. Android refuses an APK with a lower number than the installed one.
- `versionName`: the name for people, such as 1.1. Android does not compare it.

The first release is `versionCode` 2 and `versionName` 1.0, because all test builds before it had `versionCode` 1. Then repeat step 4 and "Every time" of step 5.

## Decision: code shrinking (R8) stays off

The APK is 9.8 MB and is installed by hand on one phone, so a smaller file brings nothing. Shrinking can remove or rename code that Room, Hilt, Retrofit and WorkManager find by name, and names that the app saves in its database. If it is ever turned on, run every test in [ACCEPTANCE.md](ACCEPTANCE.md) again on the shrunk build.
