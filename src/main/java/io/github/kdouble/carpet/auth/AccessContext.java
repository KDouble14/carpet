package io.github.kdouble.carpet.auth;

import io.github.kdouble.carpet.store.entity.GatewayKey;

/** 一次网关请求的访问身份：本机匿名（local），或某把网关 Key。 */
public record AccessContext(boolean loopback, GatewayKey gatewayKey) {

  public String subject() {
    if (gatewayKey != null) return "key:" + gatewayKey.name();
    return loopback ? "local" : "anonymous";
  }
}
