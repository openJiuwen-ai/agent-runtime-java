/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.infrastructure;

import java.util.List;

/**
 * Port of manager_server/infrastructure/k8s_inventory.py.
 *
 * <p>Inventory of one namespace ({@code @dataclass NamespaceInventory}).
 *
 * @param namespace namespace
 * @param components per-component inventory, in {@link K8sInventory#COMPONENT_LABEL_SELECTORS} order
 * @param k8sError client-level error (credentials / connection), null when the client could be built
 * @since 2026-12-18
 */
public record NamespaceInventory(String namespace, List<ComponentInventory> components, String k8sError) {
}
