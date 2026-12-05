package io.github.kdouble.carpet.store.entity;

/** 中转站 / 厂商（表 provider）。见 PLAN §5.1。 */
public record Provider(
    String id,
    String name,
    String preset,
    String baseUrl,
    String protocol,
    String extraHeaders,
    String errorRemap,
    boolean enabled,
    long createdAt,
    long updatedAt) {

  public static final String PROTOCOL_OPENAI_CHAT = "openai-chat";
}
