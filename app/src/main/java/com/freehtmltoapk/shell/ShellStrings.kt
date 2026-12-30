package com.freehtmltoapk.shell

import java.util.Locale

/**
 * User-visible shell text in the device language. Kept in code (not resources) so the
 * builder never has to touch resources.arsc. Falls back to English.
 */
object ShellStrings {
    enum class K { OFFLINE_T, OFFLINE_M, SERVER_T, SERVER_M, TIMEOUT_T, TIMEOUT_M, SSL_T, SSL_M, RETRY, PRESS_BACK, NO_APP, DOWNLOADING, SAVED, SAVE_FAILED, NO_PRINT }

    private val en = mapOf(
        K.OFFLINE_T to "You're offline", K.OFFLINE_M to "Check your internet connection and try again.",
        K.SERVER_T to "Can't reach the server", K.SERVER_M to "The site isn't responding right now. Please try again in a moment.",
        K.TIMEOUT_T to "Taking too long", K.TIMEOUT_M to "The page didn't finish loading. Check your connection and retry.",
        K.SSL_T to "Connection not secure", K.SSL_M to "The site's certificate couldn't be verified, so it was blocked to protect you.",
        K.RETRY to "Try again", K.PRESS_BACK to "Press back again to exit", K.NO_APP to "No app can open this link",
        K.DOWNLOADING to "Downloading", K.SAVED to "Saved", K.SAVE_FAILED to "Could not save", K.NO_PRINT to "This phone has no print service, or it is turned off.",
    )

    private val table: Map<String, Map<K, String>> = mapOf(
        "hi" to mapOf(K.OFFLINE_T to "आप ऑफ़लाइन हैं", K.OFFLINE_M to "अपना इंटरनेट कनेक्शन जाँचें और फिर से कोशिश करें।",
            K.SERVER_T to "सर्वर तक नहीं पहुँच पा रहे", K.SERVER_M to "साइट अभी जवाब नहीं दे रही है। कृपया थोड़ी देर में फिर कोशिश करें।",
            K.TIMEOUT_T to "बहुत समय लग रहा है", K.TIMEOUT_M to "पेज लोड नहीं हुआ। कनेक्शन जाँचें और फिर कोशिश करें।",
            K.SSL_T to "कनेक्शन सुरक्षित नहीं है", K.SSL_M to "साइट का प्रमाणपत्र सत्यापित नहीं हो सका, इसलिए आपकी सुरक्षा के लिए इसे रोका गया।",
            K.RETRY to "फिर से कोशिश करें", K.PRESS_BACK to "बाहर निकलने के लिए फिर से बैक दबाएँ", K.NO_APP to "इस लिंक को खोलने के लिए कोई ऐप नहीं है",
            K.DOWNLOADING to "डाउनलोड हो रहा है", K.SAVED to "सेव हो गया", K.SAVE_FAILED to "सेव नहीं हो सका", K.NO_PRINT to "इस फ़ोन में प्रिंट सेवा नहीं है या वह बंद है।"),
        "ta" to mapOf(K.OFFLINE_T to "நீங்கள் ஆஃப்லைனில் உள்ளீர்கள்", K.OFFLINE_M to "இணைய இணைப்பைச் சரிபார்த்து மீண்டும் முயலவும்.",
            K.SERVER_T to "சர்வரை அணுக முடியவில்லை", K.SERVER_M to "தளம் இப்போது பதிலளிக்கவில்லை. சிறிது நேரம் கழித்து மீண்டும் முயலவும்.",
            K.TIMEOUT_T to "அதிக நேரம் ஆகிறது", K.TIMEOUT_M to "பக்கம் ஏற்றப்படவில்லை. இணைப்பைச் சரிபார்த்து மீண்டும் முயலவும்.",
            K.SSL_T to "இணைப்பு பாதுகாப்பானது அல்ல", K.SSL_M to "தளத்தின் சான்றிதழைச் சரிபார்க்க முடியவில்லை, எனவே உங்கள் பாதுகாப்புக்காக இது தடுக்கப்பட்டது.",
            K.RETRY to "மீண்டும் முயல்க", K.PRESS_BACK to "வெளியேற மீண்டும் பின்செல் அழுத்தவும்", K.NO_APP to "இந்த இணைப்பைத் திறக்க எந்தப் பயன்பாடும் இல்லை",
            K.DOWNLOADING to "பதிவிறக்குகிறது", K.SAVED to "சேமிக்கப்பட்டது", K.SAVE_FAILED to "சேமிக்க முடியவில்லை", K.NO_PRINT to "இந்த ஃபோனில் அச்சிடும் சேவை இல்லை அல்லது அது முடக்கப்பட்டுள்ளது."),
        "es" to mapOf(K.OFFLINE_T to "Sin conexión", K.OFFLINE_M to "Revisa tu conexión a internet e inténtalo de nuevo.",
            K.SERVER_T to "No se puede conectar con el servidor", K.SERVER_M to "El sitio no responde en este momento. Inténtalo de nuevo en un rato.",
            K.TIMEOUT_T to "Está tardando demasiado", K.TIMEOUT_M to "La página no terminó de cargar. Revisa tu conexión y vuelve a intentarlo.",
            K.SSL_T to "Conexión no segura", K.SSL_M to "No se pudo verificar el certificado del sitio, así que se bloqueó para protegerte.",
            K.RETRY to "Reintentar", K.PRESS_BACK to "Pulsa atrás otra vez para salir", K.NO_APP to "Ninguna app puede abrir este enlace",
            K.DOWNLOADING to "Descargando", K.SAVED to "Guardado", K.SAVE_FAILED to "No se pudo guardar", K.NO_PRINT to "Este teléfono no tiene servicio de impresión o está desactivado."),
        "pt" to mapOf(K.OFFLINE_T to "Você está offline", K.OFFLINE_M to "Verifique sua conexão com a internet e tente novamente.",
            K.SERVER_T to "Não foi possível acessar o servidor", K.SERVER_M to "O site não está respondendo agora. Tente novamente em instantes.",
            K.TIMEOUT_T to "Está demorando muito", K.TIMEOUT_M to "A página não terminou de carregar. Verifique a conexão e tente de novo.",
            K.SSL_T to "Conexão não segura", K.SSL_M to "O certificado do site não pôde ser verificado, então ele foi bloqueado para proteger você.",
            K.RETRY to "Tentar novamente", K.PRESS_BACK to "Toque em voltar novamente para sair", K.NO_APP to "Nenhum app pode abrir este link",
            K.DOWNLOADING to "Baixando", K.SAVED to "Salvo", K.SAVE_FAILED to "Não foi possível salvar", K.NO_PRINT to "Este celular não tem serviço de impressão ou ele está desativado."),
        "in" to mapOf(K.OFFLINE_T to "Anda sedang offline", K.OFFLINE_M to "Periksa koneksi internet Anda lalu coba lagi.",
            K.SERVER_T to "Tidak dapat menjangkau server", K.SERVER_M to "Situs tidak merespons saat ini. Coba lagi sebentar lagi.",
            K.TIMEOUT_T to "Terlalu lama", K.TIMEOUT_M to "Halaman tidak selesai dimuat. Periksa koneksi lalu coba lagi.",
            K.SSL_T to "Koneksi tidak aman", K.SSL_M to "Sertifikat situs tidak dapat diverifikasi, jadi diblokir untuk melindungi Anda.",
            K.RETRY to "Coba lagi", K.PRESS_BACK to "Tekan kembali sekali lagi untuk keluar", K.NO_APP to "Tidak ada aplikasi yang dapat membuka tautan ini",
            K.DOWNLOADING to "Mengunduh", K.SAVED to "Tersimpan", K.SAVE_FAILED to "Tidak dapat menyimpan", K.NO_PRINT to "Ponsel ini tidak memiliki layanan cetak atau layanan itu dinonaktifkan."),
        "fr" to mapOf(K.OFFLINE_T to "Vous êtes hors ligne", K.OFFLINE_M to "Vérifiez votre connexion internet et réessayez.",
            K.SERVER_T to "Serveur injoignable", K.SERVER_M to "Le site ne répond pas pour le moment. Réessayez dans un instant.",
            K.TIMEOUT_T to "Chargement trop long", K.TIMEOUT_M to "La page n'a pas fini de charger. Vérifiez votre connexion et réessayez.",
            K.SSL_T to "Connexion non sécurisée", K.SSL_M to "Le certificat du site n'a pas pu être vérifié ; il a été bloqué pour vous protéger.",
            K.RETRY to "Réessayer", K.PRESS_BACK to "Appuyez de nouveau sur retour pour quitter", K.NO_APP to "Aucune application ne peut ouvrir ce lien",
            K.DOWNLOADING to "Téléchargement", K.SAVED to "Enregistré", K.SAVE_FAILED to "Échec de l'enregistrement", K.NO_PRINT to "Ce téléphone n'a pas de service d'impression, ou il est désactivé."),
        "de" to mapOf(K.OFFLINE_T to "Du bist offline", K.OFFLINE_M to "Prüfe deine Internetverbindung und versuche es erneut.",
            K.SERVER_T to "Server nicht erreichbar", K.SERVER_M to "Die Seite antwortet gerade nicht. Bitte versuche es gleich noch einmal.",
            K.TIMEOUT_T to "Das dauert zu lange", K.TIMEOUT_M to "Die Seite wurde nicht fertig geladen. Prüfe die Verbindung und versuche es erneut.",
            K.SSL_T to "Verbindung nicht sicher", K.SSL_M to "Das Zertifikat der Seite konnte nicht geprüft werden und wurde zu deinem Schutz blockiert.",
            K.RETRY to "Erneut versuchen", K.PRESS_BACK to "Zum Beenden erneut Zurück drücken", K.NO_APP to "Keine App kann diesen Link öffnen",
            K.DOWNLOADING to "Wird heruntergeladen", K.SAVED to "Gespeichert", K.SAVE_FAILED to "Speichern fehlgeschlagen", K.NO_PRINT to "Dieses Telefon hat keinen Druckdienst oder er ist deaktiviert."),
        "tr" to mapOf(K.OFFLINE_T to "Çevrimdışısınız", K.OFFLINE_M to "İnternet bağlantınızı kontrol edip tekrar deneyin.",
            K.SERVER_T to "Sunucuya ulaşılamıyor", K.SERVER_M to "Site şu anda yanıt vermiyor. Lütfen birazdan tekrar deneyin.",
            K.TIMEOUT_T to "Çok uzun sürüyor", K.TIMEOUT_M to "Sayfa yüklenemedi. Bağlantınızı kontrol edip tekrar deneyin.",
            K.SSL_T to "Bağlantı güvenli değil", K.SSL_M to "Sitenin sertifikası doğrulanamadı, bu yüzden sizi korumak için engellendi.",
            K.RETRY to "Tekrar dene", K.PRESS_BACK to "Çıkmak için tekrar geri tuşuna basın", K.NO_APP to "Bu bağlantıyı açabilecek uygulama yok",
            K.DOWNLOADING to "İndiriliyor", K.SAVED to "Kaydedildi", K.SAVE_FAILED to "Kaydedilemedi", K.NO_PRINT to "Bu telefonda yazdırma hizmeti yok veya kapalı."),
        "ru" to mapOf(K.OFFLINE_T to "Нет подключения", K.OFFLINE_M to "Проверьте подключение к интернету и попробуйте снова.",
            K.SERVER_T to "Сервер недоступен", K.SERVER_M to "Сайт сейчас не отвечает. Попробуйте ещё раз чуть позже.",
            K.TIMEOUT_T to "Слишком долго", K.TIMEOUT_M to "Страница не загрузилась. Проверьте подключение и повторите попытку.",
            K.SSL_T to "Небезопасное подключение", K.SSL_M to "Не удалось проверить сертификат сайта, поэтому он заблокирован для вашей защиты.",
            K.RETRY to "Повторить", K.PRESS_BACK to "Нажмите «Назад» ещё раз, чтобы выйти", K.NO_APP to "Нет приложения для открытия этой ссылки",
            K.DOWNLOADING to "Загрузка", K.SAVED to "Сохранено", K.SAVE_FAILED to "Не удалось сохранить", K.NO_PRINT to "На этом телефоне нет службы печати или она отключена."),
        "ar" to mapOf(K.OFFLINE_T to "أنت غير متصل", K.OFFLINE_M to "تحقق من اتصالك بالإنترنت ثم حاول مرة أخرى.",
            K.SERVER_T to "تعذّر الوصول إلى الخادم", K.SERVER_M to "الموقع لا يستجيب الآن. يرجى المحاولة بعد قليل.",
            K.TIMEOUT_T to "يستغرق وقتًا طويلًا", K.TIMEOUT_M to "لم يكتمل تحميل الصفحة. تحقق من الاتصال وأعد المحاولة.",
            K.SSL_T to "الاتصال غير آمن", K.SSL_M to "تعذّر التحقق من شهادة الموقع، لذلك تم حظره لحمايتك.",
            K.RETRY to "إعادة المحاولة", K.PRESS_BACK to "اضغط رجوع مرة أخرى للخروج", K.NO_APP to "لا يوجد تطبيق يمكنه فتح هذا الرابط",
            K.DOWNLOADING to "جارٍ التنزيل", K.SAVED to "تم الحفظ", K.SAVE_FAILED to "تعذّر الحفظ", K.NO_PRINT to "لا توجد خدمة طباعة على هذا الهاتف، أو أنها متوقفة."),
        "zh" to mapOf(K.OFFLINE_T to "您已离线", K.OFFLINE_M to "请检查网络连接后重试。",
            K.SERVER_T to "无法连接服务器", K.SERVER_M to "网站暂时没有响应，请稍后重试。",
            K.TIMEOUT_T to "加载时间过长", K.TIMEOUT_M to "页面未能加载完成，请检查网络后重试。",
            K.SSL_T to "连接不安全", K.SSL_M to "无法验证该网站的证书，为保护您已将其拦截。",
            K.RETRY to "重试", K.PRESS_BACK to "再按一次返回键退出", K.NO_APP to "没有应用可以打开此链接",
            K.DOWNLOADING to "正在下载", K.SAVED to "已保存", K.SAVE_FAILED to "保存失败", K.NO_PRINT to "此手机没有打印服务，或打印服务已关闭。"),
        "ja" to mapOf(K.OFFLINE_T to "オフラインです", K.OFFLINE_M to "インターネット接続を確認して、もう一度お試しください。",
            K.SERVER_T to "サーバーに接続できません", K.SERVER_M to "サイトが応答していません。しばらくしてからもう一度お試しください。",
            K.TIMEOUT_T to "時間がかかりすぎています", K.TIMEOUT_M to "ページの読み込みが完了しませんでした。接続を確認して再試行してください。",
            K.SSL_T to "安全な接続ではありません", K.SSL_M to "サイトの証明書を確認できなかったため、保護のためにブロックしました。",
            K.RETRY to "再試行", K.PRESS_BACK to "もう一度戻るを押すと終了します", K.NO_APP to "このリンクを開けるアプリがありません",
            K.DOWNLOADING to "ダウンロード中", K.SAVED to "保存しました", K.SAVE_FAILED to "保存できませんでした", K.NO_PRINT to "このスマートフォンには印刷サービスがないか、オフになっています。"),
        "bn" to mapOf(K.OFFLINE_T to "আপনি অফলাইনে আছেন", K.OFFLINE_M to "ইন্টারনেট সংযোগ পরীক্ষা করে আবার চেষ্টা করুন।",
            K.SERVER_T to "সার্ভারে পৌঁছানো যাচ্ছে না", K.SERVER_M to "সাইটটি এখন সাড়া দিচ্ছে না। একটু পরে আবার চেষ্টা করুন।",
            K.TIMEOUT_T to "অনেক সময় লাগছে", K.TIMEOUT_M to "পেজ লোড শেষ হয়নি। সংযোগ পরীক্ষা করে আবার চেষ্টা করুন।",
            K.SSL_T to "সংযোগ নিরাপদ নয়", K.SSL_M to "সাইটের সার্টিফিকেট যাচাই করা যায়নি, তাই আপনার সুরক্ষার জন্য এটি আটকানো হয়েছে।",
            K.RETRY to "আবার চেষ্টা করুন", K.PRESS_BACK to "বের হতে আবার ব্যাক চাপুন", K.NO_APP to "এই লিংক খোলার মতো কোনো অ্যাপ নেই",
            K.DOWNLOADING to "ডাউনলোড হচ্ছে", K.SAVED to "সেভ হয়েছে", K.SAVE_FAILED to "সেভ করা যায়নি", K.NO_PRINT to "এই ফোনে প্রিন্ট পরিষেবা নেই অথবা সেটি বন্ধ আছে।"),
    )

    fun get(key: K): String {
        val lang = Locale.getDefault().language.let { if (it == "id") "in" else it }
        return table[lang]?.get(key) ?: en.getValue(key)
    }
}
