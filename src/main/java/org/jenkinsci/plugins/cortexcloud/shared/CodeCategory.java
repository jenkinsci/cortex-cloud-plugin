package org.jenkinsci.plugins.cortexcloud.shared;

import hudson.Util;
import java.util.Locale;

/**
 * Display category of a {@code cortexcli code scan} finding. Drives the tabs on
 * the results page.
 *
 * <p>Mapping is by {@code check_type} first (values verified on CLI v0.101.0:
 * {@code SCA PACKAGE SCAN}, {@code SCA LICENSE SCAN}, {@code SECRETS SCAN}, and
 * IaC framework names such as {@code TERRAFORM}, {@code DOCKERFILE},
 * {@code KUBERNETES}), then by {@code detection_method}. Anything else is IaC,
 * because every other check type the CLI emits is an IaC framework.</p>
 *
 * <p>There is no SAST category: {@code cortexcli code scan} has no SAST
 * framework as of v0.101.0.</p>
 */
public enum CodeCategory {
    IAC("IaC"),
    SECRETS("Secrets"),
    SCA("SCA"),
    LICENSE("Licenses");

    private final String label;

    CodeCategory(String label) {
        this.label = label;
    }

    public String getLabel() {
        return label;
    }

    /** Stable lowercase id, used for HTML ids/classes. */
    public String getId() {
        return name().toLowerCase(Locale.ROOT);
    }

    public static CodeCategory from(String checkType, String detectionMethod) {
        String ct = Util.fixNull(checkType).trim().toUpperCase(Locale.ROOT);
        String dm = Util.fixNull(detectionMethod).trim().toUpperCase(Locale.ROOT);
        if (ct.contains("LICENSE") || dm.equals("CAS_LICENSE_SCANNER")) {
            return LICENSE;
        }
        if (ct.contains("SECRET") || dm.equals("CAS_SECRET_SCANNER")) {
            return SECRETS;
        }
        if (ct.startsWith("SCA") || dm.equals("CAS_CVE_SCANNER")) {
            return SCA;
        }
        return IAC;
    }
}
