/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.core.importexport;

import java.util.List;

/**
 * Port of manager_server/core/import_export/standalone.py {@code A2APolicyAdapter}.
 *
 * <p>Catalog adapter for A2A access policy templates ({@code a2a-policy}).
 *
 * @since 2026-12-18
 */
public class A2APolicyAdapter extends CatalogAdapter {
    /**
     * Creates the adapter.
     *
     * @param module standalone module helpers
     */
    public A2APolicyAdapter(Standalone module) {
        super(new CatalogKind("a2a-policy", "a2a_access_policy_template", "A2AAccessPolicy",
                List.of("a2a_access_policy_template")), module);
    }
}
