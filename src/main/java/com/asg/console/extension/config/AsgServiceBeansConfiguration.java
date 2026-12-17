package com.asg.console.extension.config;

import com.asg.console.extension.service.AccessLogCollectorService;
import com.asg.console.extension.service.AccessLogService;
import com.asg.console.extension.service.AgentGuardService;
import com.asg.console.extension.service.AgentGuardServiceImpl;
import com.asg.console.extension.service.AuditChainService;
import com.asg.console.extension.service.AuditChainServiceImpl;
import com.asg.console.extension.service.AuditLogCollectorService;
import com.asg.console.extension.service.BehaviorAnalysisService;
import com.asg.console.extension.service.BehaviorAnalysisServiceImpl;
import com.asg.console.extension.service.RedisAuditSyncService;
import com.asg.console.extension.repository.AiShadowAuthorizedDomainRepository;
import com.asg.console.extension.repository.AiShadowDetectEventRepository;
import com.asg.console.extension.service.AiChannelDerivationService;
import com.asg.console.extension.service.AiShadowDnsPolicyService;
import com.asg.console.extension.service.AiShadowService;
import com.asg.console.extension.service.AiShadowServiceImpl;
import com.asg.console.extension.service.impl.AgentAuditPersistenceService;
import com.alibaba.higress.sdk.service.WasmPluginInstanceService;
import com.alibaba.higress.sdk.service.ai.AiRouteService;
import com.alibaba.higress.sdk.service.consumer.ConsumerService;
import com.alibaba.higress.sdk.service.kubernetes.KubernetesClientService;
import com.asg.console.extension.support.UpstreamApiClientAccessor;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;

/**
 * ASG service beans formerly hand-wired in AISecGw-console SdkConfig.
 * Migrated to this extension module so the upstream SdkConfig stays untouched.
 *
 * <p>All services are constructed directly (no dependency on the upstream
 * HigressServiceProvider extension points), consuming the standard beans
 * exposed by the upstream SdkConfig.
 */
@Configuration
@EnableScheduling
public class AsgServiceBeansConfiguration {

    @Bean
    public AiShadowService aiShadowService(WasmPluginInstanceService wasmPluginInstanceService,
            ConsumerService consumerService, AiRouteService aiRouteService,
            AuditChainService auditChainService, AiShadowDnsPolicyService aiShadowDnsPolicyService,
            AiShadowDetectEventRepository aiShadowDetectEventRepository,
            AiShadowAuthorizedDomainRepository aiShadowAuthorizedDomainRepository,
            KubernetesClientService kubernetesClientService) {
        return new AiShadowServiceImpl(wasmPluginInstanceService, consumerService, aiRouteService, null,
            auditChainService, aiShadowDnsPolicyService, aiShadowDetectEventRepository,
            aiShadowAuthorizedDomainRepository, kubernetesClientService);
    }

    @Bean
    public AgentGuardService agentGuardService() {
        return new AgentGuardServiceImpl(null, 0);
    }

    @Bean
    public AuditChainService auditChainService(AgentAuditPersistenceService auditSink) {
        AuditChainServiceImpl service = new AuditChainServiceImpl(null, 0);
        service.setAuditLogSink(auditSink);
        return service;
    }

    @Bean
    public BehaviorAnalysisService behaviorAnalysisService() {
        return new BehaviorAnalysisServiceImpl(null, 0);
    }

    @Bean
    public AuditLogCollectorService auditLogCollectorService(KubernetesClientService kubernetesClientService,
            AuditChainService auditChainService) {
        return new AuditLogCollectorService(UpstreamApiClientAccessor.getApiClient(kubernetesClientService), auditChainService);
    }

    /**
     * 会话日志（全量访问留痕）旁路采集器：与事件采集共用同一 ApiClient，但只读 stdout 推 Loki，
     * 不做事件过滤，现有事件链零改动。
     */
    @Bean
    public AccessLogCollectorService accessLogCollectorService(KubernetesClientService kubernetesClientService) {
        return new AccessLogCollectorService(UpstreamApiClientAccessor.getApiClient(kubernetesClientService));
    }

    /** 会话日志查询/导出服务：封装 Loki query_range，前端不感知 Loki。 */
    @Bean
    public AccessLogService accessLogService() {
        return new AccessLogService();
    }

    /**
     * Derives the registered AI channel lists (AI Route models, authorized proxy hosts) and pushes
     * them into the ai-shadow-detect global config. Replaces the hand-maintained trusted_hosts
     * array, which had no owner and silently drifted out of date.
     */
    @Bean
    public AiChannelDerivationService aiChannelDerivationService(WasmPluginInstanceService wasmPluginInstanceService,
            AiRouteService aiRouteService, AiShadowDnsPolicyService aiShadowDnsPolicyService,
            KubernetesClientService kubernetesClientService) {
        return new AiChannelDerivationService(wasmPluginInstanceService, aiRouteService, aiShadowDnsPolicyService,
            UpstreamApiClientAccessor.getApiClient(kubernetesClientService));
    }

    /**
     * Incremental Redis -> MySQL audit sync (IR-015): covers entries written
     * directly by Wasm plugins which bypass the stdout collector path.
     */
    @Bean
    public RedisAuditSyncService redisAuditSyncService(AgentAuditPersistenceService auditSink) {
        return new RedisAuditSyncService(null, 0, auditSink);
    }

    @Bean
    public ThreadPoolTaskScheduler auditCleanupTaskScheduler() {
        ThreadPoolTaskScheduler scheduler = new ThreadPoolTaskScheduler();
        scheduler.setPoolSize(1);
        scheduler.setThreadNamePrefix("audit-cleanup-sched-");
        scheduler.setWaitForTasksToCompleteOnShutdown(true);
        scheduler.setAwaitTerminationSeconds(30);
        return scheduler;
    }

    @Bean
    public ThreadPoolTaskScheduler behaviorAnalysisTaskScheduler() {
        ThreadPoolTaskScheduler scheduler = new ThreadPoolTaskScheduler();
        scheduler.setPoolSize(2);
        scheduler.setThreadNamePrefix("behavior-analysis-sched-");
        scheduler.setWaitForTasksToCompleteOnShutdown(true);
        scheduler.setAwaitTerminationSeconds(60);
        return scheduler;
    }
}
