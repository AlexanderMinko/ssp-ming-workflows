package com.ming.workflows.loadrun;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.ming.workflows.common.CallerIdentity;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.services.sts.StsClient;
import software.amazon.awssdk.services.sts.model.GetCallerIdentityRequest;
import software.amazon.awssdk.services.sts.model.GetCallerIdentityResponse;

class ReportsBucketTest {

    @Test
    void nameIsTheAccountsBucket() {
        StsClient sts = mock(StsClient.class);
        when(sts.getCallerIdentity(any(GetCallerIdentityRequest.class)))
                .thenReturn(GetCallerIdentityResponse.builder().account("123").build());

        assertEquals("eks-dev-load-reports-123", new ReportsBucket(new CallerIdentity(sts)).name());
    }

    @Test
    void keys() {
        assertEquals("reports/load-run-state/load-run-ab.env", ReportsBucket.stateKey("load-run-ab"));
        assertEquals("reports/exchangeloadsimulation-1/profile.txt",
                ReportsBucket.profileKey("exchangeloadsimulation-1"));
        assertEquals("reports/no-report-load-run-ab/analysis/", ReportsBucket.analysisPrefix("no-report-load-run-ab"));
    }
}
