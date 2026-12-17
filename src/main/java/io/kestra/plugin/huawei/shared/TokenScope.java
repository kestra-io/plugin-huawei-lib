package io.kestra.plugin.huawei.shared;

/**
 * Determines how the project scope is encoded in the keystone token request.
 */
public enum TokenScope {
    /**
     * Token is scoped to a project (region). Most downstream services (OBS, DMS) require this.
     */
    PROJECT,
    /**
     * Token is scoped to the domain. Use for domain-wide IAM management operations.
     */
    DOMAIN
}
