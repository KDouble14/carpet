package io.github.kdouble.carpet.config;

/** carpet.* 运行参数，见 application.yml。 */
public record CarpetSettings(String dataDir, String masterKeyB64) {}
