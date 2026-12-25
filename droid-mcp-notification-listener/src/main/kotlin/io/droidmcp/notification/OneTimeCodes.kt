package io.droidmcp.notification

/**
 * Guesses from the wording whether a notification carries a one-time code (sign-in, payment), so
 * [NotificationHistory] can leave it out. Errs towards yes: a lost promo code costs little. It
 * knows the words of a dozen or so languages and misses the rest.
 */
internal object OneTimeCodes {

    fun mayContain(event: NotificationEvent): Boolean = mayContain(
        listOfNotNull(event.title, event.text, event.bigText, event.subText, event.tickerText).joinToString("\n"),
    )

    fun mayContain(text: String): Boolean = CODE.containsMatchIn(text) && WORDS.containsMatchIn(text)

    /** 4 to 10 digits, maybe spaced or dashed ("123 456"), or capitals and digits mixed ("G4K9QZ"). */
    private val CODE = Regex(
        """(?<!\d)\d(?:[ \u00a0-]?\d){3,9}(?!\d)|(?<![\p{L}\d])(?=[A-Z]*\d)(?=\d*[A-Z])[A-Z\d]{4,10}(?![\p{L}\d])""",
    )

    /** Longer words match inside others ("Sicherheitscode", "engångskod"); short ones only on their own. */
    private val WORDS = Regex(
        "code|codice|código|codigo|kód|kôd|kod(?:e|en)?(?!\\p{L})|koodi|passwor|passwort|kennwort|mot de passe|" +
            "contraseña|senha|parola|verif|authenti|" +
            "bestätigung|lozink|zapork|potvrd|hasł|şifre|doğrulama|пароль|код|" +
            "验证码|驗證碼|校验码|动态码|動態碼|認証|確認コード|暗証|인증|" +
            "(?<!\\p{L})(?:otp|pin|tan|mtan|2fa|koda|kodu|kodom|cod|codul|clave|token)(?!\\p{L})",
        RegexOption.IGNORE_CASE,
    )
}
