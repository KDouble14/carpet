package io.github.kdouble.carpet.store.entity;

/** 路由组成员（表 routing_group_member）：一个候选模型。position 小的是首选。 */
public record RoutingGroupMember(String id, String groupId, String modelId, int position, boolean enabled) {}
