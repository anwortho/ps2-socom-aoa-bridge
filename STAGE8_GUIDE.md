# دليل ترتيب وتشغيل مشروع PS2 USB AOA -> Ethernet (Stage 8)

## الملفات الأساسية بعد البناء
| الملف | الوظيفة | أين يوضع |
|---|---|---|
| `usbd.irx` | تعريف USB الأصلي للـ PS2 | جذر الفلاشة (`mass:/`) أو `Neutrino/modules/` |
| `usb_aoa.irx` | جسر USB AOA (`SIF RPC 0x004F4301`) | بجانب `usbd.irx` |
| `fake_smap.irx` | كرت إيثرنت وهمي (`fakesmap` v0.4) | بجانب `usb_aoa.irx` |
| `aoa_ping.elf` | أداة اختبار حي (`PING` + `ARP` + عداد `TX/RX`) | جذر الفلاشة (`mass:/`) |
| `app-debug.apk` | تطبيق الأندرويد (`ps2-socom-aoa-apk`) | يُثبّت على الهاتف |
| `neutrino_config/aoa-net.toml` | يحقن الملفات داخل `EE` لتبقى بعد `SifIopReset()` | مجلد إعدادات `Neutrino` |

## أين تجد ملف `.apk` في GitHub؟
تم حذف شرط `paths:` من `.github/workflows/build_android_apk.yml` حتى يُبنى **`ps2-socom-aoa-apk`** تلقائياً مع **كل `git push`**.

## الخطوة القادمة (Stage 9)
- كتابة **طبقة `SMAP` / `NetMan` shim** صغيرة تستورد مكتبة `fakesmap` حتى تتعرف ألعاب PS2 الرسمية تلقائياً على الهاتف ككرت إيثرنت أصلي.
