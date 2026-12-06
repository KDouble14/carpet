package io.github.kdouble.carpet.store.entity;

/** 路由组（表 routing_group）：一组候选模型，按顺序降级。见 PLAN §4.5。 */
public record RoutingGroup(
    String id,
    String description,
    String mode,
    boolean requireTools,
    Integer minContext,
    Double maxPriceRatio,
    boolean enabled,
    long createdAt,
    long updatedAt) {

  public static final String MODE_ORDER = "order";

  /** 有没有配闸门（没配就全放行，省得每次判一遍）。 */
  public boolean hasGuards() {
    return requireTools || minContext != null || maxPriceRatio != null;
  }
}
