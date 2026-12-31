# المرحلة الثالثة (Stage 3): محرك SLiRP + حقن Neutrino

تضيف هذه المرحلة الطبقتين اللازمتين لتحويل `usb_aoa.irx` إلى **كرت إيثرنت وهمي يعمل مع الألعاب الأصلية بدون تعديل ملفات ISO**:

1. **`android_bridge/MiniSlirpEngine.kt`**
   محرك **SLiRP / NAT** مكتوب بـ Kotlin بالكامل (بدون NDK وبدون Root) يستقبل إطارات **Ethernet II** الخام من `CMD_RAW_ETH (0x10)` ويعالج:
   - **ARP** (`10.0.2.2` بوابة افتراضية)
   - **DHCP** (يعطي الـ PS2 عنوان `10.0.2.15` وDNS `67.222.156.250` تلقائياً)
   - **ICMP Ping** (للتحقق من اختبار الشبكة داخل اللعبة)
   - **UDP NAT** + إعادة توجيه DNS تلقائية لنطاقات `dnas.playstation.org` و`pdonline.scea.com` نحو **PS Rewired** (`67.222.156.250`).

2. **`neutrino_config/aoa-net.toml`**
   ملف إعداد جاهز لمحمّل **`Neutrino`** (`ps2max32/neutrino`) لتحميل `usbd.irx` و`usb_aoa.irx` و`fake_smap.irx` داخل بيئة **`EE`** حتى تبقى الوحدات حيّة بعد **`SifIopReset()`**.

3. **`termux_tools/test_slirp_frames.py`**
   اختبار سريع لتخطيط إطارات Ethernet II / ARP.

## الخطوة المتبقية التالية (Stage 4)
- توصيل `handleRawEth` في `SocomBridgeRouter.kt` مباشرة بـ `MiniSlirpEngine.onEthernetFrameFromPs2(...)`.
- إكمال دعم **TCP NAT** داخل `MiniSlirpEngine.kt` (لأن مصادقة DNAS في SOCOM تستخدم TCP على المنفذ 443 وHTTP على المنفذ 80).
- ربط دوال `fake_smap.irx` مع `SMAP`/`NetMan` لإرسال/استقبال الإطارات عبر `usb_aoa.irx`.
