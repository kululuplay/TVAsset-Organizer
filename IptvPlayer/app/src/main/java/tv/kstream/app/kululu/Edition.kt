package tv.kstream.app.kululu

/**
 * What makes this copy of the Kstream TV player the Kululu IPTV app. The player code in tv.kstream.app is kept as close
 * to its source (kululuplay/KstreamTV-Android) as it can be; everything that exists only here lives in this package,
 * and the places where the copied code calls into it are marked "Kululu edition".
 */
object Edition {
    /** The one portal this app signs in to. There is no server field anywhere. */
    const val SERVER = "https://kululu.live"

    /** The name the portal's servers have always seen from the Kululu app; rules there may depend on it. */
    const val USER_AGENT = "KULULUPLAY"

    /**
     * Text of the features that exist only in this edition, one table per feature: language code -> key -> text, with
     * the same eleven languages as I18n.kt. Looked up before the player's own table, so a line can be replaced. A feature adds its table here.
     */
    val TEXT: List<Map<String, Map<String, String>>> = listOf(BASE_TEXT, UPDATE_TEXT, EXTRAS_TEXT, SUPPORT_TEXT)

    fun text(lang: String, key: String): String? = TEXT.firstNotNullOfOrNull { it[lang]?.get(key) }

    /** The copied player names itself in a few lines ("Exit Kstream TV?"); here the app is Kululu IPTV. */
    fun brand(text: String): String = text.replace("Kstream TV", "Kululu IPTV")
}

/** Lines of the player's own table that read differently here: the sign-in asks for no server. */
private val BASE_TEXT: Map<String, Map<String, String>> = mapOf(
    "en" to mapOf("login_sub" to "Sign in with your user name and password."),
    "tr" to mapOf("login_sub" to "Kullanıcı adınız ve şifrenizle giriş yapın."),
    "fr" to mapOf("login_sub" to "Connectez-vous avec votre nom d'utilisateur et votre mot de passe."),
    "de" to mapOf("login_sub" to "Melde dich mit Benutzername und Passwort an."),
    "it" to mapOf("login_sub" to "Accedi con nome utente e password."),
    "pt" to mapOf("login_sub" to "Inicie sessão com o seu nome de utilizador e a palavra-passe."),
    "nl" to mapOf("login_sub" to "Meld je aan met je gebruikersnaam en wachtwoord."),
    "ar" to mapOf("login_sub" to "سجّل الدخول باسم المستخدم وكلمة المرور."),
    "es" to mapOf("login_sub" to "Inicia sesión con tu nombre de usuario y contraseña."),
    "el" to mapOf("login_sub" to "Συνδεθείτε με το όνομα χρήστη και τον κωδικό σας."),
    "ru" to mapOf("login_sub" to "Войдите, указав имя пользователя и пароль."),
)
