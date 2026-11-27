package com.example.travel.map;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.CacheControl;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.reactive.function.client.WebClient;

import java.net.URI;
import java.time.Duration;
import java.util.Locale;
import java.util.Set;

/**
 * 景点实景图代理。
 *
 * <p>为什么要代理而不是前端直接引用高德图片地址：</p>
 * <ul>
 *   <li>高德返回的图片多为 http，https 页面直接引用会触发混合内容拦截；</li>
 *   <li>跨域图片会污染 canvas，导致「导出图片」功能失败；</li>
 *   <li>同源代理后浏览器缓存、导出、降级都只在一处处理。</li>
 * </ul>
 *
 * <p>安全上只允许白名单域名，拒绝带用户信息的 URL，避免被当成通用 SSRF 跳板。</p>
 */
@RestController
public class PhotoController {
    private static final Logger log = LoggerFactory.getLogger(PhotoController.class);

    private static final Set<String> ALLOWED_HOSTS = Set.of("autonavi.com", "amap.com");
    private static final Set<String> ALLOWED_PORTS = Set.of("", "80", "443");
    private static final long MAX_BYTES = 6L * 1024 * 1024;

    /** 自建实例：不使用共享的 WebClient.Builder，避免与 AI 服务的 baseUrl 互相覆盖。 */
    private final WebClient client = WebClient.builder()
            .codecs(config -> config.defaultCodecs().maxInMemorySize((int) MAX_BYTES))
            .build();

    @GetMapping("/api/photos")
    public ResponseEntity<byte[]> photo(@RequestParam("u") String url) {
        URI uri = parse(url);
        if (uri == null) return ResponseEntity.badRequest().build();

        try {
            ResponseEntity<byte[]> upstream = client.get().uri(uri)
                    .retrieve()
                    .toEntity(byte[].class)
                    .block(Duration.ofSeconds(8));
            if (upstream == null || upstream.getBody() == null || upstream.getBody().length == 0) {
                return ResponseEntity.notFound().build();
            }
            byte[] body = upstream.getBody();
            if (body.length > MAX_BYTES) return ResponseEntity.notFound().build();

            MediaType contentType = upstream.getHeaders().getContentType();
            if (contentType == null || !"image".equalsIgnoreCase(contentType.getType())) {
                contentType = MediaType.IMAGE_JPEG;
            } else {
                // 去掉上游可能携带的 charset 等参数，图片响应头保持干净
                contentType = MediaType.valueOf(contentType.getType() + "/" + contentType.getSubtype());
            }
            return ResponseEntity.ok()
                    .contentType(contentType)
                    // 图片内容不会变，长缓存能显著减少重复下载，导出图片时也更快
                    .cacheControl(CacheControl.maxAge(Duration.ofDays(7)).cachePublic())
                    .body(body);
        } catch (Exception e) {
            log.debug("[Photo] 代理失败 url={} reason={}", url, e.getMessage());
            return ResponseEntity.notFound().build();
        }
    }

    /** 校验协议、端口与域名后缀，任何一项不满足都直接拒绝。 */
    private URI parse(String url) {
        if (url == null || url.isBlank() || url.length() > 500) return null;
        try {
            URI uri = URI.create(url.trim());
            String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
            if (!scheme.equals("http") && !scheme.equals("https")) return null;
            if (uri.getUserInfo() != null) return null;

            String host = uri.getHost() == null ? "" : uri.getHost().toLowerCase(Locale.ROOT);
            boolean allowed = ALLOWED_HOSTS.stream()
                    .anyMatch(domain -> host.equals(domain) || host.endsWith("." + domain));
            if (!allowed) return null;

            String port = uri.getPort() == -1 ? "" : String.valueOf(uri.getPort());
            return ALLOWED_PORTS.contains(port) ? uri : null;
        } catch (IllegalArgumentException e) {
            return null;
        }
    }
}
