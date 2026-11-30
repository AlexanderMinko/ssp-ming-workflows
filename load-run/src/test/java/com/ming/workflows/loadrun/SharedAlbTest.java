package com.ming.workflows.loadrun;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.List;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import software.amazon.awssdk.services.elasticloadbalancingv2.ElasticLoadBalancingV2Client;
import software.amazon.awssdk.services.elasticloadbalancingv2.model.DescribeLoadBalancersRequest;
import software.amazon.awssdk.services.elasticloadbalancingv2.model.DescribeLoadBalancersResponse;
import software.amazon.awssdk.services.elasticloadbalancingv2.model.LoadBalancer;

class SharedAlbTest {

    private final ElasticLoadBalancingV2Client elb = mock(ElasticLoadBalancingV2Client.class);

    private static LoadBalancer loadBalancer(String name, String dnsName, String arn) {
        return LoadBalancer.builder().loadBalancerName(name).dnsName(dnsName).loadBalancerArn(arn).build();
    }

    @Test
    void pagesUntilTheFirstMatch() {
        LoadBalancer other = loadBalancer("k8s-other", "o.elb", "arn:o");
        LoadBalancer shared = loadBalancer("k8s-edge-shared-1", "s.elb",
                "arn:aws:elasticloadbalancing:eu-central-1:123:loadbalancer/app/k8s-edge-shared-1/abc");
        LoadBalancer later = loadBalancer("k8s-edge-shared-2", "l.elb", "arn:l");
        when(elb.describeLoadBalancers(any(DescribeLoadBalancersRequest.class))).thenReturn(
                DescribeLoadBalancersResponse.builder().loadBalancers(other).nextMarker("m-2").build(),
                DescribeLoadBalancersResponse.builder().loadBalancers(shared, later).nextMarker("m-3").build());

        LoadBalancer found = new SharedAlb(elb).find().orElseThrow();

        assertEquals("s.elb", SharedAlb.dnsName(found));
        assertEquals("app/k8s-edge-shared-1/abc", SharedAlb.cloudWatchDimension(found));
        ArgumentCaptor<DescribeLoadBalancersRequest> captor =
                ArgumentCaptor.forClass(DescribeLoadBalancersRequest.class);
        verify(elb, times(2)).describeLoadBalancers(captor.capture());
        List<DescribeLoadBalancersRequest> requests = captor.getAllValues();
        assertNull(requests.get(0).marker());
        assertEquals("m-2", requests.get(1).marker());
    }

    @Test
    void emptyWhenNoneMatches() {
        when(elb.describeLoadBalancers(any(DescribeLoadBalancersRequest.class))).thenReturn(
                DescribeLoadBalancersResponse.builder().loadBalancers(loadBalancer("k8s-other", "o.elb", "arn:o"))
                        .build());

        assertTrue(new SharedAlb(elb).find().isEmpty());
    }

    @Test
    void derivedValuesForAnIncompleteLoadBalancer() {
        LoadBalancer bare = loadBalancer("k8s-edge-shared-1", null, "arn-without-marker");

        assertEquals("", SharedAlb.dnsName(bare));
        assertEquals("arn-without-marker", SharedAlb.cloudWatchDimension(bare));
    }
}
