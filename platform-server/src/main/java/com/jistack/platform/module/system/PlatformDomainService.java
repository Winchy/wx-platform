package com.jistack.platform.module.system;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.jistack.platform.common.web.BizException;
import com.jistack.platform.module.authorizer.Authorizer;
import com.jistack.platform.module.authorizer.AuthorizerMapper;
import com.jistack.platform.wechat.client.ComponentApi;
import com.jistack.platform.wechat.client.MiniProgramApi;
import com.jistack.platform.wechat.service.WechatCaller;
import com.fasterxml.jackson.databind.JsonNode;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

/**
 * 第三方平台自身的小程序域名白名单（服务器域名 / 业务域名）。
 * 微信的规则是：授权给第三方代开发的小程序，其域名只能取自这里登记过的集合，
 * 所以授权小程序的域名配置必须以这里为前提。
 *
 * <p>白名单本身不会出现在小程序后台的 request 合法域名里：这份清单只规定「允许用哪些」，
 * 真正生效的是各小程序自己通过 /wxa/modify_domain 配置的 requestdomain。代开发发布代码时
 * 微信还会清掉小程序原先自配的域名，因此平台每次发布服务器域名都必须同步写进每个已授权小程序。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class PlatformDomainService {

    private static final String SERVER = "server";
    private static final String JUMP = "jump";

    private final WechatCaller caller;
    private final AuthorizerMapper authorizerMapper;

    public Map<String, Object> read(String kind) {
        String normalized = requireKind(kind);
        JsonNode node = invoke(normalized, "get", null, null);
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("kind", normalized);
        result.put("published", split(node.path(field(normalized, "published_")).asText("")));
        result.put("testing", split(node.path(field(normalized, "testing_")).asText("")));
        result.put("invalid", split(node.path(field(normalized, "invalid_")).asText("")));
        result.put("limit", limit(normalized));
        return result;
    }

    /**
     * 修改后微信不回清单，只回当次生效值，因此统一再读一次 get 作为界面结果。
     * 服务器域名一旦同步到全网发布版，还要把新的 published 清单补进各授权小程序的 requestdomain，
     * 否则本平台域名只存在于平台白名单里，小程序端 request 合法域名仍看不到。
     */
    public Map<String, Object> update(String kind, String action, List<String> domains,
                                      Boolean modifyPublishedTogether) {
        String normalized = requireKind(kind);
        if (!List.of("add", "delete", "set").contains(action)) {
            throw new BizException("action 只能是 add/delete/set（读取请用 action=get 或 GET 接口）");
        }
        List<String> hosts = toHosts(domains, normalized);
        if ("set".equals(action) && hosts.size() > limit(normalized)) {
            throw new BizException("域名数量超过上限 " + limit(normalized) + " 个");
        }
        invoke(normalized, action, String.join(";", hosts), modifyPublishedTogether);
        Map<String, Object> result = read(normalized);
        if (SERVER.equals(normalized) && Boolean.TRUE.equals(modifyPublishedTogether)) {
            result.put("authorizerSync", syncAll(strings(result.get("published"))));
        }
        return result;
    }

    /** 手动兜底：把平台已发布（published）的服务器域名补进全部已授权小程序。 */
    public Map<String, Object> syncAllAuthorizers() {
        return syncAll(publishedHosts());
    }

    /**
     * 发布/灰度前的单小程序兜底。发布后微信会用平台配置覆盖小程序自配的域名，
     * 因此这一步失败时必须让调用方中止发布，否则线上会整片请求失败。
     *
     * @return 本次真正补进去的域名，已存在时为空
     */
    public List<String> syncAuthorizerDomains(String appid) {
        return syncOne(appid, requestDomains(publishedHosts()));
    }

    private Map<String, Object> syncAll(List<String> hosts) {
        List<String> domains = requestDomains(hosts);
        Map<String, Object> summary = new LinkedHashMap<>();
        summary.put("domains", domains);
        if (domains.isEmpty()) {
            summary.put("total", 0);
            summary.put("succeeded", 0);
            summary.put("failed", 0);
            summary.put("results", List.of());
            summary.put("hint", "平台还没有已发布的服务器域名，未同步");
            return summary;
        }
        List<Authorizer> authorizers = authorizerMapper.selectList(new LambdaQueryWrapper<Authorizer>()
                .eq(Authorizer::getAuthState, "AUTHORIZED"));
        List<Map<String, Object>> results = new ArrayList<>();
        int succeeded = 0;
        int failed = 0;
        for (Authorizer authorizer : authorizers) {
            String appid = authorizer.getAuthorizerAppid();
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("appid", appid);
            row.put("nickName", authorizer.getNickName());
            try {
                List<String> added = syncOne(appid, domains);
                row.put("status", added.isEmpty() ? "UP_TO_DATE" : "SYNCED");
                row.put("added", added);
                succeeded++;
            } catch (RuntimeException ex) {
                // 一个小程序失败（未重新授权、额度用尽等）不能拖垮其余小程序的同步
                log.warn("同步平台服务器域名到小程序失败 appid={}：{}", appid, ex.toString());
                row.put("status", "FAILED");
                row.put("added", List.of());
                row.put("reason", ex.getMessage());
                failed++;
            }
            results.add(row);
        }
        summary.put("total", authorizers.size());
        summary.put("succeeded", succeeded);
        summary.put("failed", failed);
        summary.put("results", results);
        return summary;
    }

    /**
     * 平台白名单存的是裸主机名，小程序 requestdomain 要求带 https://；先读当前清单只提交缺失项：
     * 微信对 modify_domain 每月只给 50 次额度，重复 add 也会被算一次。
     */
    private List<String> syncOne(String appid, List<String> domains) {
        if (domains.isEmpty()) {
            return List.of();
        }
        JsonNode current = caller.authorizer(appid, "modify_domain",
                (api, token) -> MiniProgramApi.modifyDomain(api, token, "get", Map.of()));
        Set<String> existing = new LinkedHashSet<>();
        current.path("requestdomain").forEach(item -> existing.add(normalizeDomain(item.asText())));

        List<String> missing = new ArrayList<>();
        for (String domain : domains) {
            if (!existing.contains(normalizeDomain(domain))) {
                missing.add(domain);
            }
        }
        if (missing.isEmpty()) {
            return List.of();
        }
        JsonNode added = caller.authorizer(appid, "modify_domain",
                (api, token) -> MiniProgramApi.modifyDomain(api, token, "add", Map.of("requestdomain", missing)));
        // errcode=0 也可能带 invalid_* / no_icp_domain：微信只接收了一部分，不能当成功
        List<String> rejected = new ArrayList<>();
        added.path("invalid_requestdomain").forEach(item -> rejected.add(item.asText()));
        added.path("no_icp_domain").forEach(item -> rejected.add(item.asText()));
        if (!rejected.isEmpty()) {
            throw new BizException(502, "微信未接受这些 request 域名（不在平台白名单或未备案）："
                    + String.join("、", rejected));
        }
        log.info("已把平台服务器域名补进小程序 requestdomain appid={} domains={}", appid, missing);
        return missing;
    }

    private List<String> publishedHosts() {
        JsonNode node = invoke(SERVER, "get", null, null);
        return split(node.path("published_wxa_server_domain").asText(""));
    }

    private static List<String> requestDomains(List<String> hosts) {
        List<String> domains = new ArrayList<>();
        for (String host : hosts) {
            String bare = toHost(host);
            if (bare.isEmpty()) {
                continue;
            }
            String domain = "https://" + bare;
            if (!domains.contains(domain)) {
                domains.add(domain);
            }
        }
        return domains;
    }

    /** 比较时忽略大小写与结尾斜杠：微信返回的域名格式不完全稳定。 */
    private static String normalizeDomain(String value) {
        String normalized = value == null ? "" : value.trim().toLowerCase(Locale.ROOT);
        while (normalized.endsWith("/")) {
            normalized = normalized.substring(0, normalized.length() - 1);
        }
        return normalized;
    }

    @SuppressWarnings("unchecked")
    private static List<String> strings(Object value) {
        return value instanceof List<?> list ? (List<String>) list : List.of();
    }

    private JsonNode invoke(String kind, String action, String domainValue, Boolean modifyPublishedTogether) {
        String apiAction = SERVER.equals(kind) ? "modify_wxa_server_domain" : "modify_wxa_jump_domain";
        return caller.component(apiAction, (api, token) -> SERVER.equals(kind)
                ? ComponentApi.modifyWxaServerDomain(api, token, action, domainValue, modifyPublishedTogether)
                : ComponentApi.modifyWxaJumpDomain(api, token, action, domainValue, modifyPublishedTogether));
    }

    /** 平台级业务域名校验文件：放到域名根目录后，微信才接受该域名。 */
    public Map<String, Object> confirmFile() {
        JsonNode node = caller.component("get_domain_confirmfile", ComponentApi::getPlatformDomainConfirmFile);
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("fileName", node.path("file_name").asText(""));
        result.put("fileContent", node.path("file_content").asText(""));
        return result;
    }

    private static String requireKind(String kind) {
        if (SERVER.equals(kind) || JUMP.equals(kind)) return kind;
        throw new BizException("域名类型只能是 server（服务器域名）或 jump（业务域名），当前 " + kind);
    }

    private static String field(String kind, String prefix) {
        return prefix + (SERVER.equals(kind) ? "wxa_server_domain" : "wxa_jump_h5_domain");
    }

    private static int limit(String kind) {
        return SERVER.equals(kind) ? 1000 : 300;
    }

    /** 微信要求裸主机名：形如 www.qq.com，不带协议头、路径和端口。 */
    private static List<String> toHosts(List<String> input, String kind) {
        List<String> hosts = new ArrayList<>();
        if (input != null) {
            for (String item : input) {
                String host = toHost(item);
                if (!host.isEmpty() && !hosts.contains(host)) hosts.add(host);
            }
        }
        if (hosts.isEmpty()) {
            throw new BizException("域名列表不能为空，请填写形如 www.qq.com 的主机名（要移除域名请用 delete 指定具体条目）");
        }
        return hosts;
    }

    private static String toHost(String raw) {
        if (raw == null) return "";
        String value = raw.trim();
        value = value.replaceFirst("(?i)^https?://", "");
        int slash = value.indexOf('/');
        if (slash >= 0) value = value.substring(0, slash);
        if (value.indexOf(':') >= 0) {
            throw new BizException("域名不能带端口：" + raw.trim());
        }
        return value.replaceAll("\\.+$", "");
    }

    private static List<String> split(String joined) {
        List<String> items = new ArrayList<>();
        if (joined == null || joined.isBlank()) return items;
        for (String part : joined.split(";")) {
            String value = part.trim();
            if (!value.isEmpty() && !items.contains(value)) items.add(value);
        }
        return items;
    }
}
