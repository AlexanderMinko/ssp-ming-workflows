package com.ming.workflows.loadrun;

import software.amazon.awssdk.services.sts.StsClient;
import software.amazon.awssdk.services.sts.model.GetCallerIdentityRequest;

/**
 * The account's load-run reports bucket, {@code eks-dev-load-reports-<account id>} (ssp-ming-exchange-terraform
 * {@code load/04-reports.tf}), and where load-run puts things in it. Everything lives under {@code reports/}, the only
 * prefix the workflow's role may list.
 */
public final class ReportsBucket {

    private static final String NAME_PREFIX = "eks-dev-load-reports-";
    private static final String REPORTS = "reports/";

    private final StsClient sts;

    public ReportsBucket(StsClient sts) {
        this.sts = sts;
    }

    /** The bucket of the caller's account: one STS call. */
    public String name() {
        return NAME_PREFIX + sts.getCallerIdentity(GetCallerIdentityRequest.builder().build()).account();
    }

    /** The workflow's state file: {@code name=value} lines that the steps hand to each other. */
    public static String stateKey(String workflowName) {
        return REPORTS + "load-run-state/" + workflowName + ".env";
    }

    /** The {@code profile.txt} that {@code scripts/run.sh} writes into a run's Gatling report folder. */
    public static String profileKey(String runFolder) {
        return REPORTS + runFolder + "/profile.txt";
    }

    /** Where collect uploads a run's analysis: {@code folder} is the Gatling report folder or {@code no-report-…}. */
    public static String analysisPrefix(String folder) {
        return REPORTS + folder + "/analysis/";
    }
}
