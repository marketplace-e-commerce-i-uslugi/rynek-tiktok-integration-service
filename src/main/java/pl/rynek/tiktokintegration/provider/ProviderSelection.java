package pl.rynek.tiktokintegration.provider;

/**
 * Wybór dostawcy wideo. Jawne {@code TIKTOK_PROVIDER} ({@code sandbox} albo {@code tiktok}) wygrywa; bez niego TikTok włącza się
 * sam, gdy jest {@code TIKTOK_CLIENT_KEY}, a bez klucza działa symulator. Warunki wykluczają się, więc w kontekście jest zawsze
 * dokładnie jeden {@link VideoProvider}, a strony symulatora nie istnieją przy prawdziwym TikToku.
 */
public final class ProviderSelection {

    private static final String PROVIDER = "'${rynek.tiktok.provider:}'";
    private static final String KEY = "'${rynek.tiktok.client-key:}'";

    public static final String SANDBOX_ON = PROVIDER + "=='sandbox' or (" + PROVIDER + "=='' and " + KEY + "=='')";
    public static final String TIKTOK_ON = PROVIDER + "=='tiktok' or (" + PROVIDER + "=='' and " + KEY + "!='')";

    private ProviderSelection() {
    }
}
