package io.github.kdouble.carpet.provider;

/**
 * 上游协议适配器。P0 只有 OpenAI Chat Completions；P4 增加 Responses / Anthropic Messages。
 * router 只认这个接口，不知道 HTTP 的细节。
 */
public interface ProviderClient {

  /**
   * POST {baseUrl}/chat/completions。
   *
   * @param baseUrl provider 的 base_url，如 https://api.example.com/v1
   * @param secret  上游 Key 明文（只在内存里走一遭，不得写日志）
   * @param body    客户端的原始请求体，原样转发
   * @param stream  是否流式；只影响 Accept 与超时，不改 body
   */
  UpstreamResponse chat(String baseUrl, String secret, byte[] body, boolean stream);
}
