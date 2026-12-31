# PS2 SOCOM AOA USB Bridge (Starter Kit)

مشروع مبدئي مبني مباشرة فوق جسر **`opticraft-oea-v3`** الخاص بك (`MAGIC = 0x4F43` و`SIF RPC 0x004F4301`)، مصمم لإكمال التطوير عبر **Termux** و**GitHub Actions** بدون كمبيوتر.

## محتويات الحزمة
- `ps2_aoa_irx/`: وحدة `usb_aoa.irx` الأصلية الخاصة بك (جاهزة للبناء تلقائياً على GitHub باستخدام `ps2dev/ps2dev:latest`).
- `android_bridge/`:
  - `BridgeProtocol.kt`: نسخة مطوّرة v2.0 تحافظ على التوافق مع v1.0 وتضيف `CMD_RAW_ETH (0x10)` و`CMD_DNS_QUERY (0x11)` و`CMD_SET_DNS (0x12)`.
  - `SocomBridgeRouter.kt`: موجّه نظيف بدون `Netty189` يعيد توجيه نطاقات `dnas.playstation.org` و`pdonline.scea.com` تلقائياً إلى **`67.222.156.250`** (PS Rewired) أو إلى سيرفرك الخاص.
  - `accessory_filter.xml`: متوافق مع v1.0 (`OptiCraft`) وv2.0 (`PS2-Bridge`).
- `termux_tools/`:
  - `socom_dns_proxy.py`: خادم DNS Proxy خفيف بـ Python (بدون مكتبات خارجية) يعمل داخل Termux.
  - `test_bridge_frame.py`: اختبار ذاتي لبروتوكول الإطارات `0x4F43`.
- `.github/workflows/build_irx.yml`: يبني ملف `usb_aoa.irx` تلقائياً على GitHub عند كل `git push`.

## أوامر Termux السريعة
```bash
# 1. فك الضغط واختبار البروتوكول
unzip ps2-socom-aoa-bridge.zip
cd ps2-socom-aoa-bridge
python3 termux_tools/test_bridge_frame.py

# 2. تجربة DNS Proxy محلياً (للاختبار أو للاستخدام مع محوّل إيثرنت / جسر)
python3 termux_tools/socom_dns_proxy.py --port 5353 --redirect-ip 67.222.156.250

# 3. رفع المشروع إلى GitHub لبناء usb_aoa.irx تلقائياً
git init
git add .
git commit -m "Initial PS2 SOCOM AOA USB bridge kit"
git branch -M main
git remote add origin https://github.com/<USERNAME>/<REPO>.git
git push -u origin main
```

## ملاحظات تقنية مهمة للمرحلة القادمة
- لتشغيل الجسر مع **SOCOM الأصلية** (التي تقوم بـ `IOP Reset`)، يلزم أحد مسارين:
  1. حقن `usb_aoa.irx` + طبقة `Fake SMAP` عبر `IOPRP` / محمّل يبقى في الذاكرة بعد إعادة تشغيل الـ IOP.
  2. أو دمج بروتوكول `0x4F43` مع مشروع التفكيك المفتوح **`socom-cc/reCOM`** على GitHub.
- لاستضافة سيرفر SOCOM 2 خاص بدلاً من `67.222.156.250`، راجع **`FatalityDevelopment/Socom2Multiplayer`**.
