package pl.rynek.tiktokintegration.provider;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

/** TikTok sprawdzany na lokalnym serwerze HTTP udającym API TikToka: bez prawdziwych kluczy i bez Dockera. */
class TikTokVideoProviderTests {

    private static final ObjectMapper JSON = JsonMapper.builder().build();

    private HttpServer server;
    private final List<String> requests = new ArrayList<>();
    private final List<String> bodies = new ArrayList<>();
    private volatile int tokenStatus = 200;
    private volatile String tokenReply = "{\"access_token\":\"act.1\",\"expires_in\":86400,\"open_id\":\"oid-1\",\"refresh_expires_in\":31536000,"
            + "\"refresh_token\":\"rft.1\",\"scope\":\"user.info.basic,video.list\",\"token_type\":\"Bearer\"}";

    @BeforeEach
    void start() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", this::handle);
        server.start();
    }

    @AfterEach
    void stop() {
        server.stop(0);
    }

    private void handle(HttpExchange e) throws IOException {
        requests.add(e.getRequestMethod() + " " + e.getRequestURI() + " auth=" + e.getRequestHeaders().getFirst("Authorization"));
        bodies.add(URLDecoder.decode(new String(e.getRequestBody().readAllBytes(), StandardCharsets.UTF_8), StandardCharsets.UTF_8));
        String path = e.getRequestURI().getPath();
        int status = 200;
        String reply;
        if (path.equals("/v2/oauth/token/")) {
            status = tokenStatus;
            reply = tokenReply;
        } else if (path.equals("/v2/oauth/revoke/")) {
            reply = "{}";
        } else if (path.equals("/v2/user/info/")) {
            reply = "{\"data\":{\"user\":{\"open_id\":\"oid-1\",\"display_name\":\"Sklep Ani\"}},\"error\":{\"code\":\"ok\",\"message\":\"\"}}";
        } else if (path.equals("/v2/video/list/")) {
            reply = "{\"data\":{\"videos\":[{\"id\":\"7001\",\"title\":\"Test wiertarki\",\"duration\":58,\"cover_image_url\":\"https://p.tiktok/c.jpg\","
                    + "\"embed_link\":\"https://www.tiktok.com/embed/v2/7001\",\"view_count\":1200,\"width\":720,\"height\":1280},"
                    + "{\"id\":\"7002\",\"title\":\"\",\"video_description\":\"Opis zamiast tytułu\",\"duration\":20,\"width\":1280,\"height\":720}],"
                    + "\"cursor\":1700000000000,\"has_more\":true},\"error\":{\"code\":\"ok\",\"message\":\"\"}}";
        } else if (path.equals("/oembed")) {
            reply = "{\"title\":\"Unboxing\",\"thumbnail_url\":\"https://p.tiktok/t.jpg\",\"author_name\":\"konto\"}";
        } else if (path.equals("/v2/post/publish/status/fetch/")) {
            reply = "{\"data\":{\"status\":\"PUBLISH_COMPLETE\"},\"error\":{\"code\":\"ok\",\"message\":\"\"}}";
        } else {
            status = 404;
            reply = "{}";
        }
        byte[] out = reply.getBytes(StandardCharsets.UTF_8);
        e.getResponseHeaders().add("Content-Type", "application/json");
        e.sendResponseHeaders(status, out.length);
        e.getResponseBody().write(out);
        e.close();
    }

    private TikTokVideoProvider provider() {
        String base = "http://127.0.0.1:" + server.getAddress().getPort();
        return new TikTokVideoProvider("ck_test", "cs_test", "https://api.example.pl/", "user.info.basic,video.list", base, "https://www.tiktok.com", base, JSON);
    }

    @Test
    void authorizeUrlCarriesClientKeyScopesRedirectAndState() {
        String url = provider().authorizeUrl("st4te");

        assertThat(url).startsWith("https://www.tiktok.com/v2/auth/authorize/?client_key=ck_test")
                .contains("scope=user.info.basic%2Cvideo.list").contains("response_type=code").contains("state=st4te")
                .contains("redirect_uri=https%3A%2F%2Fapi.example.pl%2Fapi%2Fv1%2Ftiktok%2Fcallback");
    }

    @Test
    void codeIsExchangedForTokens() {
        VideoProvider.Tokens t = provider().exchange("auth-code");

        assertThat(t.accessToken()).isEqualTo("act.1");
        assertThat(t.refreshToken()).isEqualTo("rft.1");
        assertThat(t.openId()).isEqualTo("oid-1");
        assertThat(t.accessTtl().toSeconds()).isEqualTo(86400);
        assertThat(t.scopes()).containsExactly("user.info.basic", "video.list");
        assertThat(bodies.getFirst()).contains("client_key=ck_test").contains("client_secret=cs_test").contains("code=auth-code")
                .contains("grant_type=authorization_code").contains("redirect_uri=https://api.example.pl/api/v1/tiktok/callback");
    }

    @Test
    void refreshUsesRefreshGrant() {
        provider().refresh("rft.0");
        assertThat(bodies.getFirst()).contains("grant_type=refresh_token").contains("refresh_token=rft.0");
    }

    @Test
    void rejectedCodeBecomesProviderExceptionWithTikTokDescription() {
        tokenStatus = 400;
        tokenReply = "{\"error\":\"invalid_grant\",\"error_description\":\"Authorization code is expired.\"}";

        assertThatThrownBy(() -> provider().exchange("old"))
                .isInstanceOf(VideoProvider.ProviderException.class).hasMessageContaining("Authorization code is expired");
    }

    @Test
    void blankCodeIsRejectedWithoutCallingTikTok() {
        assertThatThrownBy(() -> provider().exchange(" ")).isInstanceOf(VideoProvider.ProviderException.class);
        assertThat(requests).isEmpty();
    }

    @Test
    void accountNameComesFromUserInfo() {
        assertThat(provider().account("act.1").displayName()).isEqualTo("Sklep Ani");
        assertThat(requests.getFirst()).contains("GET /v2/user/info/?fields=open_id,display_name").contains("auth=Bearer act.1");
    }

    @Test
    void videosAreMappedWithOrientationAndNextCursor() {
        VideoProvider.VideoPage page = provider().listVideos("act.1", "1600000000000", 50);

        assertThat(page.items()).hasSize(2);
        var first = page.items().getFirst();
        assertThat(first.externalId()).isEqualTo("7001");
        assertThat(first.title()).isEqualTo("Test wiertarki");
        assertThat(first.vertical()).isTrue();
        assertThat(first.viewCount()).isEqualTo(1200);
        assertThat(first.embedUrl()).isEqualTo("https://www.tiktok.com/embed/v2/7001");
        var second = page.items().get(1);
        assertThat(second.title()).isEqualTo("Opis zamiast tytułu");
        assertThat(second.vertical()).isFalse();
        assertThat(second.embedUrl()).isEqualTo("https://www.tiktok.com/embed/v2/7002");
        assertThat(page.nextCursor()).isEqualTo("1700000000000");
        assertThat(bodies.getFirst()).contains("\"max_count\":20").contains("\"cursor\":1600000000000");
    }

    @Test
    void oembedUsesVideoIdFromLink() {
        VideoProvider.Oembed o = provider().oembed("https://www.tiktok.com/@konto/video/7234567890123456789?lang=pl");

        assertThat(o.externalId()).isEqualTo("7234567890123456789");
        assertThat(o.title()).isEqualTo("Unboxing");
        assertThat(o.embedUrl()).isEqualTo("https://www.tiktok.com/embed/v2/7234567890123456789");
        assertThat(o.coverUrl()).isEqualTo("https://p.tiktok/t.jpg");
    }

    @Test
    void badLinkIsRejectedWithoutCallingTikTok() {
        assertThatThrownBy(() -> provider().oembed("https://example.com/film")).isInstanceOf(VideoProvider.ProviderException.class);
        assertThat(requests).isEmpty();
    }

    @Test
    void publishingIsNotSupportedAndSaysWhy() {
        assertThatThrownBy(() -> provider().initPost("act.1", "Tytuł"))
                .isInstanceOf(VideoProvider.ProviderException.class).hasMessageContaining("zatwierdzenia");
    }

    @Test
    void publishStatusIsMapped() {
        assertThat(provider().postStatus("act.1", "pub-1")).isEqualTo(VideoProvider.PostState.PUBLISHED);
    }

    @Test
    void requiresKeyAndSecret() {
        assertThatThrownBy(() -> new TikTokVideoProvider("", "s", "https://a", "x", "http://x", "http://x", "http://x", JSON))
                .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> new TikTokVideoProvider("k", "", "https://a", "x", "http://x", "http://x", "http://x", JSON))
                .isInstanceOf(IllegalStateException.class);
    }
}
