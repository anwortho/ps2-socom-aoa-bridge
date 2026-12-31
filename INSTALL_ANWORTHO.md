# دليل التركيب الكامل — PS2 AOA Net (by anwortho)

## 1. ملفات الـ PS2 (`ps2-socom-aoa-bundle`)
انسخ هذه الملفات الأربعة في **جذر الفلاشة USB (`mass:/`)**:
- `usbd.irx`
- `usb_aoa.irx`
- `fake_smap.irx`
- `netman_aoa.irx`
- `aoa_ping.elf` (أداة الاختبار)

## 2. تطبيق الأندرويد (`ps2-socom-aoa-apk`)
1. نزّل `app-debug.apk` من GitHub Actions وثبّته على الهاتف (سيظهر بالاسم **`PS2 AOA Net — anwortho`** مع شارتك الخاصة).
2. افتح التطبيق واسمح باستثناء البطارية (للبقاء مستيقظاً).

## 3. اختبار الاتصال (إثبات البايتات > 0)
1. شغّل **`aoa_ping.elf`** على PS2 عبر uLaunchELF / wLaunchELF.
2. وصّل الهاتف بكابل USB بمنفذ PS2.
3. يجب أن يظهر على الشاشة: **`PING:PASS  ARP:PASS  TX:>0B  RX:>0B`**.

## 4. تشغيله مع الألعاب عبر `Neutrino`
1. انسخ `usbd.irx`, `usb_aoa.irx`, `fake_smap.irx`, `netman_aoa.irx` داخل مجلد `modules/` في **Neutrino**.
2. انسخ `neutrino_config/aoa-net.toml` داخل مجلد `config/` في **Neutrino** وفعّله (`aoa-usb-net-anwortho`) لتبقى الوحدات حيّة بعد إعادة تشغيل `SifIopReset()`.
