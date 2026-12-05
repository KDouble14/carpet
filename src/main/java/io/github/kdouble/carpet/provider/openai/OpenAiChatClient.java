package io.github.kdouble.carpet.provider.openai;

import io.github.kdouble.carpet.common.ApiException;
import io.github.kdouble.carpet.provider.ProviderClient;
import io.github.kdouble.carpet.provider.UpstreamResponse;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/** OpenAI Chat Completions 上游。绝大多数中转站都是这个协议。 */
@Component
public class OpenAiChatClient implements ProviderClient {
  private static final Logger log = LoggerFactory.getLogger(OpenAiChatClient.class);

  /** 锁 HTTP/1.1：个别中转站在 HTTP/2 下 SSE 表现异常。连接超时必须有，否则上游挂起会占住线程。 */
  private final HttpClient http = HttpClient.newBuilder()
      .version(HttpClient.Version.HTTP_1_1)
      .connectTimeout(Duration.ofSeconds(10))
      .followRedirects(HttpClient.Redirect.NORMAL)
      .build();

  @Override
  public UpstreamResponse chat(String baseUrl, String secret, byte[] body, boolean stream) {
    String url = stripTrailingSlash(baseUrl) + "/chat/completions";
    HttpRequest request = HttpRequest.newBuilder(URI.create(url))
        // JDK HttpClient 的 timeout 覆盖到"响应头到达"为止；之后读流不受限（SSE 可能很长）
        .timeout(Duration.ofSeconds(stream ? 600 : 300))
        .header("Authorization", "Bearer " + secret)
        .header("Content-Type", "application/json")
        .header("Accept", stream ? "text/event-stream" : "application/json")
        .POST(HttpRequest.BodyPublishers.ofByteArray(body))
        .build();

    long start = System.nanoTime();
    try {
      HttpResponse<InputStream> resp = http.send(request, HttpResponse.BodyHandlers.ofInputStream());
      String contentType = resp.headers().firstValue("content-type").orElse("application/json");
      log.info("upstream {} -> {} in {} ms", url, resp.statusCode(), (System.nanoTime() - start) / 1_000_000);
      return new UpstreamResponse(resp.statusCode(), contentType, resp.body());
    } catch (IOException e) {
      throw ApiException.upstream("upstream_unreachable", "cannot reach upstream " + url + ": " + e.getMessage());
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw ApiException.upstream("interrupted", "interrupted while calling upstream " + url);
    }
  }

  static String stripTrailingSlash(String s) {
    String t = s.trim();
    while (t.endsWith("/")) t = t.substring(0, t.length() - 1);
    return t;
  }
}
