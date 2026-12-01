package pl.rynek.tiktokintegration.provider;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression;
import org.springframework.http.MediaType;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.util.LinkedMultiValueMap;
import org.springframework.util.MultiValueMap;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.RestClientResponseException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * Prawdziwy TikTok (Login Kit v2, Display API, oEmbed). Włącza się sam, gdy ustawione jest {@code TIKTOK_CLIENT_KEY}
 * ({@code TIKTOK_CLIENT_SECRET} też jest wymagany). Zakresy domyślnie {@code user.info.basic} i {@code video.list}: te nie
 * wymagają audytu. Publikacji filmów z Rynku ({@link #initPost}) nie ma, bo Content Posting API wymaga zatwierdzenia aplikacji
 * przez TikTok, a interfejs nie przekazuje pliku filmu. {@code redirect_uri} ({@code <TIKTOK_PUBLIC_URL>/api/v1/tiktok/callback})
 * trzeba zarejestrować w konsoli TikToka dokładnie w tej postaci.
 */
@Component
@ConditionalOnExpression(ProviderSelection.TIKTOK_ON)
public class TikTokVideoProvider implements VideoProvider {

    public static final String NAME = "tiktok";
    private static final Pattern LINK = Pattern.compile("^https?://(?:www\\.)?tiktok\\.com/@([A-Za-z0-9._]{1,64})/video/(\\d{6,25})(?:[/?#].*)?$");
    private static final String VIDEO_FIELDS = "id,title,video_description,duration,cover_image_url,embed_link,view_count,width,height";

    private final RestClient api;
    private final RestClient web;
    private final ObjectMapper json;
    private final String clientKey;
    private final String clientSecret;
    private final String redirectUri;
    private final String authUrl;
    private final String scopes;

    public TikTokVideoProvider(@Value("${rynek.tiktok.client-key:}") String clientKey,
                               @Value("${rynek.tiktok.client-secret:}") String clientSecret,
                               @Value("${rynek.tiktok.public-url}") String publicUrl,
                               @Value("${rynek.tiktok.scopes:user.info.basic,video.list}") String scopes,
                               @Value("${rynek.tiktok.api-url:https://open.tiktokapis.com}") String apiUrl,
                               @Value("${rynek.tiktok.auth-url:https://www.tiktok.com}") String authUrl,
                               @Value("${rynek.tiktok.oembed-url:https://www.tiktok.com}") String oembedUrl,
                               ObjectMapper json) {
        if (clientKey.isBlank() || clientSecret.isBlank()) {
            throw new IllegalStateException("TikTok wymaga TIKTOK_CLIENT_KEY i TIKTOK_CLIENT_SECRET (z konsoli TikTok for Developers).");
        }
        JdkClientHttpRequestFactory requests = new JdkClientHttpRequestFactory();
        requests.setReadTimeout(Duration.ofSeconds(15));
        this.api = RestClient.builder().baseUrl(apiUrl).requestFactory(requests).build();
        this.web = RestClient.builder().baseUrl(oembedUrl).requestFactory(requests).build();
        this.json = json;
        this.clientKey = clientKey;
        this.clientSecret = clientSecret;
        this.redirectUri = publicUrl.replaceAll("/+$", "") + "/api/v1/tiktok/callback";
        this.authUrl = authUrl.replaceAll("/+$", "");
        this.scopes = scopes;
    }

    @Override
    public String authorizeUrl(String state) {
        return authUrl + "/v2/auth/authorize/?client_key=" + enc(clientKey) + "&scope=" + enc(scopes)
                + "&response_type=code&redirect_uri=" + enc(redirectUri) + "&state=" + enc(state);
    }

    @Override
    public Tokens exchange(String code) {
        if (code == null || code.isBlank()) {
            throw new ProviderException("TikTok odrzucił kod autoryzacji.");
        }
        MultiValueMap<String, String> form = credentials();
        form.add("code", code);
        form.add("grant_type", "authorization_code");
        form.add("redirect_uri", redirectUri);
        return tokens(postForm("/v2/oauth/token/", form));
    }

    @Override
    public Tokens refresh(String refreshToken) {
        MultiValueMap<String, String> form = credentials();
        form.add("grant_type", "refresh_token");
        form.add("refresh_token", refreshToken);
        return tokens(postForm("/v2/oauth/token/", form));
    }

    @Override
    public void revoke(String accessToken) {
        MultiValueMap<String, String> form = credentials();
        form.add("token", accessToken);
        postForm("/v2/oauth/revoke/", form);
    }

    @Override
    public Account account(String accessToken) {
        JsonNode body = call(() -> api.get().uri("/v2/user/info/?fields=open_id,display_name")
                .header("Authorization", "Bearer " + accessToken).retrieve().body(JsonNode.class));
        failOnError(body);
        String name = body.path("data").path("user").path("display_name").asText("");
        return new Account(name.isBlank() ? "Konto TikTok" : name);
    }

    @Override
    public VideoPage listVideos(String accessToken, String cursor, int maxCount) {
        Map<String, Object> request = new java.util.LinkedHashMap<>();
        request.put("max_count", Math.max(1, Math.min(20, maxCount)));
        if (cursor != null && !cursor.isBlank()) {
            try {
                request.put("cursor", Long.parseLong(cursor));
            } catch (NumberFormatException e) {
                throw new ProviderException("Nieprawidłowy kursor listy filmów.");
            }
        }
        JsonNode body = call(() -> api.post().uri("/v2/video/list/?fields=" + VIDEO_FIELDS).contentType(MediaType.APPLICATION_JSON)
                .header("Authorization", "Bearer " + accessToken).body(request).retrieve().body(JsonNode.class));
        failOnError(body);
        return videoPage(body);
    }

    @Override
    public Oembed oembed(String link) {
        Matcher m = link == null ? null : LINK.matcher(link.trim());
        if (m == null || !m.matches()) {
            throw new ProviderException("Podaj link do filmu TikTok, np. https://www.tiktok.com/@konto/video/1234567890123456789.");
        }
        String id = m.group(2);
        JsonNode body = call(() -> web.get().uri(uri -> uri.path("/oembed").queryParam("url", link.trim()).build())
                .retrieve().body(JsonNode.class));
        String title = body == null ? "" : body.path("title").asText("");
        String cover = body == null ? "" : body.path("thumbnail_url").asText("");
        return new Oembed(id, title.isBlank() ? "Film @" + m.group(1) : title, "https://www.tiktok.com/embed/v2/" + id, cover.isBlank() ? null : cover);
    }

    /** Publikacja z Rynku wymaga audytu Content Posting API u TikToka, więc jej nie obsługujemy. */
    @Override
    public String initPost(String accessToken, String title) {
        throw new ProviderException("Publikacja filmów z Rynku na TikToku wymaga zatwierdzenia aplikacji przez TikTok. "
                + "Opublikuj film w aplikacji TikTok, a w Rynku podepnij go do oferty.");
    }

    @Override
    public PostState postStatus(String accessToken, String publishId) {
        JsonNode body = call(() -> api.post().uri("/v2/post/publish/status/fetch/").contentType(MediaType.APPLICATION_JSON)
                .header("Authorization", "Bearer " + accessToken).body(Map.of("publish_id", publishId)).retrieve().body(JsonNode.class));
        failOnError(body);
        return switch (body.path("data").path("status").asText("")) {
            case "PUBLISH_COMPLETE" -> PostState.PUBLISHED;
            case "FAILED" -> PostState.FAILED;
            default -> PostState.PROCESSING;
        };
    }

    // ---- pomocnicze (statyczne części są testowane osobno) ----

    static Tokens tokens(JsonNode body) {
        if (body == null || body.path("access_token").asText("").isBlank()) {
            throw new ProviderException("TikTok odrzucił żądanie: " + describeError(body));
        }
        List<String> scopes = Arrays.stream(body.path("scope").asText("").split(",")).map(String::trim).filter(s -> !s.isEmpty()).toList();
        return new Tokens(body.path("access_token").asText(), body.path("refresh_token").asText(null),
                Duration.ofSeconds(body.path("expires_in").asLong(86400)), Duration.ofSeconds(body.path("refresh_expires_in").asLong(31536000)),
                body.path("open_id").asText(null), scopes);
    }

    static VideoPage videoPage(JsonNode body) {
        List<ProviderVideo> items = new ArrayList<>();
        for (JsonNode v : body.path("data").path("videos")) {
            String title = v.path("title").asText("");
            if (title.isBlank()) {
                title = v.path("video_description").asText("");
            }
            int width = v.path("width").asInt(0);
            int height = v.path("height").asInt(0);
            String cover = v.path("cover_image_url").asText("");
            String embed = v.path("embed_link").asText("");
            items.add(new ProviderVideo(v.path("id").asText(), title.isBlank() ? "Film z TikToka" : title, v.path("duration").asInt(0),
                    cover.isBlank() ? null : cover, embed.isBlank() ? "https://www.tiktok.com/embed/v2/" + v.path("id").asText() : embed,
                    height > width, v.path("view_count").asLong(0), false));
        }
        boolean more = body.path("data").path("has_more").asBoolean(false);
        return new VideoPage(items, more ? body.path("data").path("cursor").asText(null) : null);
    }

    private static String describeError(JsonNode body) {
        if (body == null) {
            return "pusta odpowiedź";
        }
        String error = body.path("error_description").asText(body.path("error").path("message").asText(body.path("error").asText("")));
        return error.isBlank() ? "nieznany błąd" : error;
    }

    private static void failOnError(JsonNode body) {
        if (body == null) {
            throw new ProviderException("TikTok nie zwrócił odpowiedzi.");
        }
        JsonNode error = body.path("error");
        String code = error.path("code").asText("ok");
        if (!code.equals("ok")) {
            throw new ProviderException("TikTok odrzucił żądanie: " + error.path("message").asText(code));
        }
    }

    private MultiValueMap<String, String> credentials() {
        MultiValueMap<String, String> form = new LinkedMultiValueMap<>();
        form.add("client_key", clientKey);
        form.add("client_secret", clientSecret);
        return form;
    }

    private JsonNode postForm(String path, MultiValueMap<String, String> form) {
        return call(() -> api.post().uri(path).contentType(MediaType.APPLICATION_FORM_URLENCODED).body(form).retrieve().body(JsonNode.class));
    }

    /** Błąd HTTP z TikToka ma w treści {@code error} i {@code error_description}; wychodzi jako {@link ProviderException}. */
    private JsonNode call(java.util.function.Supplier<JsonNode> request) {
        try {
            return request.get();
        } catch (RestClientResponseException e) {
            String detail;
            try {
                detail = describeError(json.readTree(e.getResponseBodyAsString()));
            } catch (RuntimeException parse) {
                detail = e.getStatusText();
            }
            throw new ProviderException("TikTok odrzucił żądanie: " + detail);
        } catch (RestClientException e) {
            throw new ProviderException("TikTok jest chwilowo niedostępny.");
        }
    }

    private static String enc(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8);
    }
}
