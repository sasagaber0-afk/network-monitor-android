package com.myapps.networkmonitor.ui.screens

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import com.myapps.networkmonitor.service.DashboardUiState
import java.util.Locale

internal enum class GuideCategory(val titleEn: String, val titleAr: String) {
    ALL("All", "الكل"),
    QUICK_START("Quick Start", "البداية السريعة"),
    NETWORK_SSID("Wi-Fi & Hotspot", "الشبكة والهوتسبوت"),
    APPS_VPN("Apps & VPN Guard", "التطبيقات والـ VPN"),
    ROUTER("Huawei Router", "راوتر هواوي"),
    VODAFONE("Ana Vodafone", "أنا فودافون"),
    ANALYTICS_SETTINGS("Analytics & Settings", "التحليلات والإعدادات"),
}

internal data class GuideSection(
    val id: String,
    val category: GuideCategory,
    val titleEn: String,
    val titleAr: String,
    val summaryEn: String,
    val summaryAr: String,
    val stepsEn: List<String>,
    val stepsAr: List<String>,
    val tipEn: String,
    val tipAr: String,
    val actionLabelEn: String,
    val actionLabelAr: String,
    val targetRoute: String,
)

internal fun allUserGuideSections(): List<GuideSection> = listOf(
    GuideSection(
        id = "quick_start",
        category = GuideCategory.QUICK_START,
        titleEn = "1. First-Time Setup & Required Permissions",
        titleAr = "١. الإعداد الأولي والأذونات المطلوبة",
        summaryEn = "Grant local permissions once so per-app usage, real Wi-Fi names, alerts, and speed limits work reliably.",
        summaryAr = "فعّل الأذونات المحلية مرة واحدة حتى تعمل قراءة استهلاك التطبيقات واسم الشبكة الحقيقي والتنبيهات والتحكم في السرعة بدقة.",
        stepsEn = listOf(
            "Open Settings -> Permissions & Battery Setup (or tap Grant Missing Permissions on Overview).",
            "Allow Usage Access so Android NetworkStatsManager can count per-app Wi-Fi/Cellular traffic.",
            "Allow Notifications so the live speed ticker, 80%/100% app quota warnings, and Vodafone alerts appear.",
            "Allow Precise Location (and Nearby Wi-Fi Devices on Android 13+) AND turn ON device Location Services.",
            "Allow Unrestricted Battery Usage so the OEM does not stop monitoring in the background.",
            "Optional: Grant VPN Consent when you are ready to block domains, throttle speeds, or cut hotspot internet.",
        ),
        stepsAr = listOf(
            "افتح الإعدادات -> الأذونات وإعداد البطارية (أو اضغط منح الأذونات الناقصة في الشاشة الرئيسية).",
            "فعّل صلاحية Usage Access ليتمكن النظام من قياس استهلاك كل تطبيق على الواي فاي والبيانات.",
            "اسمح بالإشعارات لظهور شريط السرعة الحي وتنبيهات ٨٠٪ و١٠٠٪ لباقات التطبيقات وتنبيهات فودافون.",
            "اسمح بالموقع الدقيق Precise Location (والأجهزة القريبة على أندرويد ١٣+) وتأكد من تشغيل زر الموقع GPS على الهاتف.",
            "فعّل استثناء البطارية (Unrestricted) حتى لا يغلق النظام خدمة المراقبة في الخلفية.",
            "اختياري: امنح موافقة الـ VPN المحلي عند رغبتك في حظر مواقع أو تحديد سرعة التطبيقات أو قطع الإنترنت.",
        ),
        tipEn = "Android 13+ sideloaded APKs: if an accessibility/special permission is greyed out, open App Info -> top-right 3-dot menu -> Allow restricted settings.",
        tipAr = "في تثبيت APK خارج المتجر على أندرويد ١٣+: لو ظهر زر إذن مغلقاً، افتح معلومات التطبيق -> القائمة الثلاثية أعلى الشاشة -> السماح بالإعدادات المقيدة.",
        actionLabelEn = "Open Permissions & Setup",
        actionLabelAr = "فتح صفحة الأذونات والإعداد",
        targetRoute = "setup",
    ),
    GuideSection(
        id = "overview_ssid",
        category = GuideCategory.NETWORK_SSID,
        titleEn = "2. Live Speed, Wi-Fi Name (SSID) & Hotspot Switch",
        titleAr = "٢. شاشة السرعة الحية، اسم الواي فاي وتحديد الهوتسبوت",
        summaryEn = "Monitor live Download/Upload speed, today's volume, cycle total, and why Android sometimes hides Wi-Fi names.",
        summaryAr = "راقب سرعة التحميل والرفع اللحظية واستهلاك اليوم والدورة، وتعرّف على سبب إخفاء أندرويد لاسم الواي فاي أحياناً.",
        stepsEn = listOf(
            "Live Throughput shows current B/s (or bps) and a 60-second sparkline updated while monitoring is active.",
            "Active Network displays the real Wi-Fi SSID (e.g. home router name) from Android Connectivity callbacks.",
            "If Wi-Fi shows 'Wi-Fi — Name unavailable', check the hint card right below it to enable Location Services or Location permission.",
            "Tap the 'Fixed LAN / Wi-Fi' or 'Hotspot' chip to manually override whether the current network is treated as a hotspot.",
            "Your override and cycle quota progress persist automatically in local SQLite across restarts and service ticks.",
        ),
        stepsAr = listOf(
            "تعرض بطاقة Live Throughput السرعة الحالية ومخطط آخر ٦٠ ثانية بشكل مباشر أثناء عمل الخدمة.",
            "تعرض بطاقة الشبكة النشطة الاسم الحقيقي لشبكة الواي فاي (SSID) مباشرة من نظام أندرويد.",
            "إذا ظهر 'Wi-Fi — Name unavailable'، اتبع رسالة التوجيه أسفل الاسم لتشغيل خدمة الموقع أو إذن الموقع الدقيق.",
            "اضغط على شارة 'Fixed LAN / Wi-Fi' أو 'Hotspot' لتبديل تصنيف الشبكة الحالية يدوياً كـ Hotspot أو شبكة ثابتة.",
            "يتم حفظ التصنيف اليدوي وحساب الاستهلاك تلقائياً في قاعدة البيانات المحلية SQLite ولا يضيع مع التحديثات أو إعادة التشغيل.",
        ),
        tipEn = "You can also pin the NetworkMonitor home screen widget to view live speed and Vodafone remaining quota without opening the app.",
        tipAr = "يمكنك إضافة الويدجت (Widget) إلى الشاشة الرئيسية للهاتف لمتابعة السرعة والباقة المتبقية في فودافون فوراً.",
        actionLabelEn = "Go to Overview",
        actionLabelAr = "الانتقال للشاشة الرئيسية",
        targetRoute = "overview",
    ),
    GuideSection(
        id = "apps_vpn",
        category = GuideCategory.APPS_VPN,
        titleEn = "3. Apps Firewall, Speed Limiter, Daily/Monthly Quotas & Guard",
        titleAr = "٣. جدار الحماية، تحديد السرعة، وحصص التطبيقات اليومية والشهرية",
        summaryEn = "Throttle total speed or individual apps, block domains locally, set Daily/Monthly app limits, or cut internet immediately.",
        summaryAr = "تحكم في سرعة الإنترنت الكلية أو سرعة كل تطبيق على حدة، احظر النطاقات محلياً، حدد باقة يومية/شهرية للتطبيق، أو اقطع الاتصال بضغطة زر.",
        stepsEn = listOf(
            "Turn ON Local VPN Firewall at the top of the Apps tab (Android will ask for local VPN consent once).",
            "Choose Guard Mode: مباشر (Off/Direct routing), مراقبة (Monitor DNS/domains), توفير (Data Saver blocks background/social domains), or قطع النت (Kill Net blocks all guarded traffic).",
            "Use 'Global Speed Limiter' presets (Off, 256 KB/s, 512 KB/s, 1 MB/s, 2 MB/s) to cap overall VPN relay throughput.",
            "Add any website (e.g. youtube.com) under 'Custom VPN Blocked Domains' and tap Block to filter it via local DNS.",
            "On any app row: toggle its switch to Block it completely, pick a speed cap chip, or tap 'Set Quota' to configure a Daily or Monthly MB limit.",
            "Use the Android Quick Settings Tile ('حماية فودافون') from your notification shade for 1-tap Guard toggling; Drain Mode shuts the VPN down gently when traffic settles.",
        ),
        stepsAr = listOf(
            "فعّل مفتاح جدار الحماية المحلي (Local VPN) في أعلى تبويب التطبيقات (سيطلب أندرويد موافقة VPN محلي مرة واحدة).",
            "اختر وضع الحماية: مباشر (إيقاف)، مراقبة (رصد النطاقات)، توفير (حظر النطاقات الثقيلة)، أو قطع النت (إيقاف الاتصال كلياً عند الطوارئ).",
            "استخدم أزرار 'Global Speed Limiter' لتحديد سقف السرعة الكلية عبر النفق (من 256 KB/s حتى 2 MB/s).",
            "أضف أي دومين (مثل youtube.com) في خانة النطاقات المحظورة واضغط Block لمنع الوصول إليه محلياً عبر DNS.",
            "لكل تطبيق في القائمة: استخدم المفتاح لحظره كلياً، أو اختر سرعة محددة له، أو اضغط 'Set Quota' لتعيين حد استهلاك يومي (Daily) أو شهري (Monthly) بالميجابايت.",
            "يمكنك استخدام أيقونة البلاطة السريعة (Quick Settings Tile) من شريط الإشعارات لتغيير وضع الحماية بسرعة؛ وعند الإيقاف ينتظر وضع Drain Mode هبوط التحميلات بأمان.",
        ),
        tipEn = "Android allows only one active VpnService at a time. Enabling another external VPN app will stop NetworkMonitor's local firewall.",
        tipAr = "يسمح نظام أندرويد بتشغيل خدمة VPN واحدة فقط في نفس الوقت، لذا تشغيل تطبيق VPN خارجي سيوقف جدار الحماية المحلي مؤقتاً.",
        actionLabelEn = "Open Apps & VPN",
        actionLabelAr = "فتح التطبيقات والـ VPN",
        targetRoute = "apps",
    ),
    GuideSection(
        id = "huawei_router",
        category = GuideCategory.ROUTER,
        titleEn = "4. Huawei B535 / HiLink Router Control",
        titleAr = "٤. إدارة راوتر هواوي (Huawei B535 / HiLink)",
        summaryEn = "Sign in to your Huawei router over Wi-Fi to inspect 4G/5G signal, block devices, filter DNS/sites, pin IPs, lock LTE bands, and read SMS/USSD.",
        summaryAr = "سجل الدخول إلى راوتر هواوي عبر الواي فاي لمتابعة إشارة الشبكة، حظر الأجهزة، ضبط DNS وتصفية المواقع، تثبيت IP، اختيار ترددات 4G، وقراءة الرسائل وUSSD.",
        stepsEn = listOf(
            "Connect your phone to the Huawei router Wi-Fi (gateway typically 192.168.1.1 or 192.168.8.1).",
            "Under 'Router Admin Sign-In', enter Username (default admin) and your Admin Password, then tap 'Save & Authenticate' (encrypted with Keystore Tink).",
            "Status sub-tab: view RSRP/RSRQ/SINR signal metrics, active Band, WAN IP, and toggle Mobile Data.",
            "Devices sub-tab: view connected Wi-Fi clients, block/unblock specific devices, or pin a static DHCP IP.",
            "Web & DNS sub-tab: apply CleanBrowsing DNS presets, tap Verify Live DNS, block websites per device, or enable DoH bypass protection.",
            "4G Bands, SMS/USSD & Schedules tabs: select LTE bands/antennas, run USSD codes, view router SMS, configure monthly quota warning, or safely reboot when needed.",
        ),
        stepsAr = listOf(
            "اتصل بشبكة واي فاي الراوتر (عنوان البوابة غالباً 192.168.1.1 أو 192.168.8.1).",
            "في بطاقة تسجيل دخول الراوتر، أدخل اسم المستخدم (عادة admin) وكلمة سر الراوتر واضغط 'Save & Authenticate' (تُحفظ مشفرة بـ Android Keystore).",
            "تبويب Status: يعرض جودة الإشارة RSRP / RSRQ / SINR والتردد النشط وWAN IP مع زر تشغيل/إيقاف البيانات.",
            "تبويب Devices: يعرض الأجهزة المتصلة مع إمكانية حظر/فك حظر أي جهاز أو تثبيت IP ثابت له.",
            "تبويب Web & DNS: يتيح تفعيل DNS حماية العائلة (CleanBrowsing) والتحقق الفوري منه وحظر مواقع محددة لكل جهاز.",
            "تبويبات 4G Bands وSMS/USSD وSchedules: لاختيار ترددات الجيل الرابع ونوع الهوائي، وتشغيل أكواد USSD، وضبط باقة الراوتر أو إعادة تشغيله.",
        ),
        tipEn = "Read-only Refresh Telemetry works even before saving admin credentials on many HiLink routers; admin password is required for device blocks, band changes, SMS, and reboot.",
        tipAr = "قراءة حالة الإشارة والبيانات الأساسية تعمل في بعض راوترات HiLink قبل تسجيل الدخول، بينما تتطلب تعديلات الحظر والترددات والرسائل كلمة مرور الأدمن.",
        actionLabelEn = "Open Router",
        actionLabelAr = "فتح تبويب الراوتر",
        targetRoute = "router",
    ),
    GuideSection(
        id = "vodafone_companion",
        category = GuideCategory.VODAFONE,
        titleEn = "5. Ana Vodafone Balance Sync, SMS Import, Telegram & Cloudflare",
        titleAr = "٥. مزامنة أنا فودافون، رسائل الرصيد، تليجرام وCloudflare",
        summaryEn = "Track remaining Vodafone Egypt quota & balance via Web Portal login, cURL/HAR import, or Arabic SMS parsing, plus forward alerts to Telegram/Cloudflare.",
        summaryAr = "تابع المتبقي من باقة ورصيد فودافون مصر عبر تسجيل الدخول بالمتصفح الداخلي أو لصق cURL/ملف HAR أو رسالة الرصيد العربية، وأرسل التنبيهات لتليجرام وCloudflare.",
        stepsEn = listOf(
            "Option A (WebView): Tap 'Open WebView Portal Login', sign in on Ana Vodafone inside the embedded window, then capture/return.",
            "Option B (Paste cURL or SMS): Paste a copied Ana Vodafone API cURL command OR paste a Vodafone Arabic balance SMS (such as *365*0# summary) directly and tap Import.",
            "Option C (HAR File): Choose 'Import HAR' and select an exported browser network trace (.har).",
            "Set your low-quota / burst alert thresholds under Guard configuration, then tap 'Sync Now' to refresh.",
            "Companion Sync: Enter your Telegram Bot Token + Chat ID (and test delivery) or your Cloudflare Worker URL + API Secret to mirror status remotely.",
        ),
        stepsAr = listOf(
            "الطريقة الأولى (WebView): اضغط 'WebView Portal Login' وسجل دخولك في صفحة أنا فودافون داخل التطبيق ثم التقط الجلسة وعُد.",
            "الطريقة الثانية (لصق cURL أو رسالة SMS): الصق أمر cURL لطلب الباقة أو الصق نص رسالة رصيد فودافون العربية (مثل رد كود *365*0#) واضغط استيراد ليتم تحليل الميجابايت والوحدات تلقائياً.",
            "الطريقة الثالثة (ملف HAR): اختر ملف .har مسجل للجلسة لاستخراج بيانات المزامنة.",
            "اضبط حدود التنبيه عند انخفاض الباقة أو الاستهلاك المفاجئ، ثم اضغط 'Sync Now' للتحديث.",
            "للمتابعة عن بُعد: أدخل رمز بوت تليجرام وChat ID أو رابط Cloudflare Worker والمفتاح السري (تُحفظ مشفرة في الخزنة).",
        ),
        tipEn = "All tokens, router passwords, and Telegram/Cloudflare secrets are encrypted locally using Android Keystore Tink AES256-GCM — never exported in plain SQLite backups.",
        tipAr = "كل رموز الجلسة وكلمات سر الراوتر ومفاتيح تليجرام وCloudflare تُشفر محلياً عبر Android Keystore Tink ولا تظهر في النسخ الاحتياطية العادية.",
        actionLabelEn = "Open Vodafone",
        actionLabelAr = "فتح تبويب فودافون",
        targetRoute = "vodafone",
    ),
    GuideSection(
        id = "analytics_quality_settings",
        category = GuideCategory.ANALYTICS_SETTINGS,
        titleEn = "6. Quality Probes, Analytics Forecasts, Themes & Updates",
        titleAr = "٦. اختبار الجودة، تحليلات الاستهلاك، المظهر والتحديثات",
        summaryEn = "Measure Ping & Cloudflare speeds, forecast billing cycle exhaustion, export CSV/SQLite backups, customize colors/AMOLED, and verify signed GitHub updates.",
        summaryAr = "افحص البينج وسرعة الإنترنت، توقّع موعد انتهاء الباقة الشهرية، صدّر بيانات CSV أو نسخة SQLite، خصّص الألوان والوضع الأسود AMOLED، وتأكد من تحديثات GitHub الموقعة.",
        stepsEn = listOf(
            "Quality tab: tap Run Quality Probe for Gateway & Internet latency + Public IP/ISP, or start Cloudflare Speed Test for download/upload bandwidth.",
            "Analytics (top bar chart icon): pick any saved network profile, set Monthly Quota (GB) & Reset Day (1..31), view 24 Hours / 7 Days / 30 Days charts + Cycle Burn Forecast, and Export CSV or Backup SQLite.",
            "Settings (top bar gear icon): pick Speed Unit (Bytes/s vs Bits/s), Ticker Style & Content, App Language (System / English / العربية RTL), and Auto-Start on Boot.",
            "Under Appearance & Colors: switch Theme Mode (System/Dark/Light), pick from 7 preset Color Palettes (+ Dynamic on Android 12+), or toggle AMOLED Pure Black.",
            "Tap 'Check GitHub Releases for Updates' to check for newer signed APK releases verified against the pinned signing certificate SHA-256.",
        ),
        stepsAr = listOf(
            "تبويب Quality: اضغط فحص الجودة لقياس زمن الاستجابة للراوتر والإنترنت ومعرفة مزود الخدمة وعنوان IP العام، أو شغل اختبار سرعة Cloudflare.",
            "التحليلات (أيقونة الرسم البياني بالأعلى): اختر ملف أي شبكة، حدد الباقة الشهرية ويوم التجديد، اعرض تقارير ٢٤ ساعة / ٧ أيام / ٣٠ يوماً، وتصدير CSV أو نسخ قاعدة البيانات احتياطياً.",
            "الإعدادات (أيقونة الترس بالأعلى): اختر وحدة السرعة (Bytes/s أو Bits/s)، شكل إشعار الشريط، لغة التطبيق (النظام / الإنجليزية / العربية RTL)، والتشغيل التلقائي عند الإقلاع.",
            "قسم المظهر والألوان: بدّل بين الفاتح/الداكن، اختر من ٧ لوحات ألوان (+ Dynamic في أندرويد ١٢+)، أو فعّل الأسود الحقيقي لشاشات AMOLED.",
            "اضغط 'Check GitHub Releases for Updates' للتحقق من توفر إصدار أحدث موقّع ومطابق لبصمة شهادة التطبيق.",
        ),
        tipEn = "CSV exports and SQLite backups use FileProvider so you can save or share them directly without needing broad external storage permission.",
        tipAr = "تصدير ملفات CSV والنسخ الاحتياطي SQLite يعمل مباشرة عبر FileProvider بأمان دون الحاجة لأذونات تخزين عامة.",
        actionLabelEn = "Open Analytics",
        actionLabelAr = "فتح التحليلات والتقارير",
        targetRoute = "analytics",
    ),
)

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun UserGuideScreen(
    state: DashboardUiState,
    onNavigateRoute: (String) -> Unit,
) {
    val defaultArabic = state.preferences.appLanguage == "ar" ||
        (state.preferences.appLanguage == "system" && Locale.getDefault().language == "ar")
    var isArabic by rememberSaveable(state.preferences.appLanguage) { mutableStateOf(defaultArabic) }
    var searchQuery by rememberSaveable { mutableStateOf("") }
    var selectedCategory by rememberSaveable { mutableStateOf(GuideCategory.ALL) }
    var expandedId by rememberSaveable { mutableStateOf("quick_start") }

    val sections = allUserGuideSections().filter { section ->
        val matchesCategory = selectedCategory == GuideCategory.ALL || section.category == selectedCategory
        val query = searchQuery.trim()
        val matchesSearch = if (query.isEmpty()) {
            true
        } else {
            section.titleEn.contains(query, ignoreCase = true) ||
                section.titleAr.contains(query, ignoreCase = true) ||
                section.summaryEn.contains(query, ignoreCase = true) ||
                section.summaryAr.contains(query, ignoreCase = true) ||
                section.stepsEn.any { it.contains(query, ignoreCase = true) } ||
                section.stepsAr.any { it.contains(query, ignoreCase = true) } ||
                section.tipEn.contains(query, ignoreCase = true) ||
                section.tipAr.contains(query, ignoreCase = true)
        }
        matchesCategory && matchesSearch
    }

    val guideDir = if (isArabic) LayoutDirection.Rtl else LayoutDirection.Ltr
    CompositionLocalProvider(LocalLayoutDirection provides guideDir) {
        LazyColumn(
            modifier = Modifier.fillMaxSize().padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            item {
                Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.primaryContainer)) {
                    Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(
                            text = if (isArabic) "دليل استخدام مراقب الشبكة (NetworkMonitor)" else "NetworkMonitor User Guide",
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.Bold,
                        )
                        Text(
                            text = if (isArabic) {
                                "شرح عملي خطوة بخطوة لتشغيل المراقبة، قراءة اسم الشبكة بدقة، التحكم في التطبيقات والراوتر، ومزامنة باقة فودافون."
                            } else {
                                "Step-by-step walkthrough covering permissions, accurate Wi-Fi naming, VPN firewall & quotas, Huawei router, Vodafone sync, and analytics."
                            },
                            style = MaterialTheme.typography.bodySmall,
                        )
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            FilterChip(
                                selected = isArabic,
                                onClick = { isArabic = true },
                                label = { Text("العربية") },
                            )
                            FilterChip(
                                selected = !isArabic,
                                onClick = { isArabic = false },
                                label = { Text("English") },
                            )
                            OutlinedButton(onClick = { onNavigateRoute("setup") }) {
                                Text(if (isArabic) "فحص الأذونات الآن" else "Check Permissions")
                            }
                        }
                    }
                }
            }

            item {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(
                        value = searchQuery,
                        onValueChange = { searchQuery = it },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                        label = { Text(if (isArabic) "ابحث في دليل الاستخدام (مثلاً: VPN، راوتر، فودافون، SSID)" else "Search guide (e.g. VPN, Router, Vodafone, SSID)") },
                    )
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        GuideCategory.entries.forEach { cat ->
                            FilterChip(
                                selected = selectedCategory == cat,
                                onClick = { selectedCategory = cat },
                                label = { Text(if (isArabic) cat.titleAr else cat.titleEn) },
                            )
                        }
                    }
                }
            }

            if (sections.isEmpty()) {
                item {
                    Card {
                        Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            Text(
                                text = if (isArabic) "لا توجد نتائج مطابقة للبحث." else "No matching guide topics found.",
                                fontWeight = FontWeight.SemiBold,
                            )
                            OutlinedButton(onClick = {
                                searchQuery = ""
                                selectedCategory = GuideCategory.ALL
                            }) {
                                Text(if (isArabic) "عرض كل الأقسام" else "Show All Topics")
                            }
                        }
                    }
                }
            } else {
                items(sections, key = { it.id }) { section ->
                    val isExpanded = expandedId == section.id || searchQuery.isNotBlank()
                    GuideTopicCard(
                        section = section,
                        isArabic = isArabic,
                        isExpanded = isExpanded,
                        onToggleExpand = {
                            expandedId = if (expandedId == section.id) "" else section.id
                        },
                        onJump = { onNavigateRoute(section.targetRoute) },
                    )
                }
            }
        }
    }
}

@Composable
private fun GuideTopicCard(
    section: GuideSection,
    isArabic: Boolean,
    isExpanded: Boolean,
    onToggleExpand: () -> Unit,
    onJump: () -> Unit,
) {
    Card {
        Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth().clickable(onClick = onToggleExpand),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(Modifier.weight(1f).padding(end = 8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(
                        text = if (isArabic) section.titleAr else section.titleEn,
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold,
                    )
                    Text(
                        text = if (isArabic) section.summaryAr else section.summaryEn,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Icon(
                    imageVector = if (isExpanded) Icons.Default.ExpandLess else Icons.Default.ExpandMore,
                    contentDescription = if (isExpanded) "Collapse" else "Expand",
                )
            }

            if (isExpanded) {
                HorizontalDivider()
                val steps = if (isArabic) section.stepsAr else section.stepsEn
                steps.forEachIndexed { idx, step ->
                    Text(
                        text = "${idx + 1}. $step",
                        style = MaterialTheme.typography.bodyMedium,
                    )
                }
                Card(
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant),
                ) {
                    Text(
                        text = if (isArabic) "ملاحظة: ${section.tipAr}" else "Tip: ${section.tipEn}",
                        style = MaterialTheme.typography.bodySmall,
                        modifier = Modifier.fillMaxWidth().padding(10.dp),
                    )
                }
                Button(onClick = onJump) {
                    Text(if (isArabic) section.actionLabelAr else section.actionLabelEn)
                }
            }
        }
    }
}
