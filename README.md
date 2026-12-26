# JK Builder

Java/Kotlin project ko phone par hi compile karke signed APK banane wala Android app.

## Pipeline
aapt2 compile/link -> kotlinc (optional) -> ECJ (Java) -> D8 -> classes.dex APK mein -> sign

## Toolchain (zaroori — app mein bundled nahi hai)
Folder: `/sdcard/JKBuilder/toolchain/`

| File | Kya hai |
|---|---|
| `aapt2` | ARM binary (Termux ka `aapt2` package) |
| `android.jar` | SDK platform jar (e.g. android-33) |
| `ecj-dex.jar` | Eclipse compiler, `d8` se dex kiya hua |
| `d8-dex.jar` | R8/D8, dex kiya hua |
| `apksig-dex.jar` | apksig, dex kiya hua |
| `debug.p12` | PKCS12 keystore, alias `key`, password `android` |
| `kotlin-compiler-dex.jar`, `kotlin-stdlib.jar` | sirf Kotlin ke liye (optional) |

Jars ko dex karne ka tareeka: `d8 --output out/ tool.jar` phir `out/classes.dex` ko zip karke `xxx-dex.jar` bana lo.

## Project layout (Sketchware-style)
```
MyApp/
  AndroidManifest.xml
  java/com/example/app/MainActivity.java   (.kt bhi chalega)
  res/
  assets/   (optional)
  libs/     (optional .jar)
```
Output: `MyApp/build/app-signed.apk`

## Build karna
Is folder ko Android Studio mein open karke Run karo (ya Gradle se assemble). Pehli baar storage permission allow karna.

## Limits
- Kotlin compiler Android par bahut bhaari hai (RAM + time); 4GB device par fail ho sakta hai. Pehle sirf Java se test karo.
- Android 10+ par `/sdcard` se direct exec nahi hota, isliye app toolchain ko apne private folder mein copy karta hai (targetSdk 28 isi wajah se).
- Resources ke liye AndroidX/AppCompat jaisi libs ka R aur aar support abhi nahi hai.
