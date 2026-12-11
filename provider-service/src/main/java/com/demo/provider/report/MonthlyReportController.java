package com.demo.provider.report;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;

/**
 * 月度报表手动触发接口（调试 / 补发用）—— 2026-12-11 新增。
 *
 * <pre>
 * GET /provider/sales/monthly/trigger                  → 按今天算「上个月」发
 * GET /provider/sales/monthly/trigger?date=2026-12-01  → 按指定发送日算「上个月」发
 * GET /provider/sales/monthly/trigger?month=2026-11    → 直接指定要发的月份（更直观）
 * </pre>
 *
 * <p>⚠ 安全说明（2026-12-11 安全审查后加固）：
 * <ul>
 *   <li>provider-service 的 /provider/** 整体无鉴权（项目现状，与 SD1/SD2/SD3/SD4 的
 *       trigger 接口一致），这里无法单独引入 Spring Security 而不改动全站。</li>
 *   <li>因此加了<b>强制共享令牌</b>兜底：必须配置 {@code report.monthly.trigger-token}，
 *       调用时必须带 {@code &token=xxx}，否则一律拒绝（fail-closed）。
 *       未配置令牌时接口直接返回失败，不会因为漏配而裸奔触发。</li>
 *   <li>异常不再把原始 message 回给调用方（避免泄漏路径/收件人/SQL 细节），只返回通用提示，
 *       细节写服务端日志。</li>
 * </ul>
 */
@RestController
@RequestMapping("/provider/sales/monthly")
public class MonthlyReportController {

    private static final Logger log = LoggerFactory.getLogger(MonthlyReportController.class);
    private static final DateTimeFormatter DTF = DateTimeFormatter.ofPattern("yyyy-MM-dd");
    private static final DateTimeFormatter MTF = DateTimeFormatter.ofPattern("yyyy-MM");

    @Autowired
    private MonthlyReportScheduler monthlyReportScheduler;

    /** 触发令牌：必须配置；未配置时接口一律拒绝（fail-closed），避免裸奔触发 */
    @Value("${report.monthly.trigger-token:}")
    private String triggerToken;

    @GetMapping("/trigger")
    public String trigger(@RequestParam(required = false) String date,
                          @RequestParam(required = false) String month,
                          @RequestParam(required = false) String token) {

        // ★ fail-closed：没配置令牌 = 全部拒绝，而不是放行
        String expected = triggerToken == null ? "" : triggerToken.trim();
        if (expected.isEmpty()) {
            log.warn("[月度报表] 拒绝触发：未配置 report.monthly.trigger-token");
            return "触发失败：服务端未配置 report.monthly.trigger-token";
        }
        if (token == null || token.trim().isEmpty() || !constantTimeEquals(expected, token.trim())) {
            log.warn("[月度报表] 拒绝未授权触发");
            return "触发失败：令牌无效";
        }

        LocalDate sendDate;
        try {
            if (month != null && !month.trim().isEmpty()) {
                // 指定月份 → 用该月的下个月 1 号作为发送日，保证算出「上个月」= 指定月份
                LocalDate target = LocalDate.parse(month.trim() + "-01", DTF);
                sendDate = target.plusMonths(1);
            } else if (date != null && !date.trim().isEmpty()) {
                sendDate = LocalDate.parse(date.trim(), DTF);
            } else {
                sendDate = LocalDate.now();
            }
        } catch (DateTimeParseException e) {
            return "日期格式错误：date 用 yyyy-MM-dd，month 用 yyyy-MM";
        }

        log.info("[月度报表] 手动触发，发送日={}（将发送 {} 的月报）",
                sendDate.format(DTF), sendDate.minusMonths(1).format(MTF));
        try {
            // 执行明细只写日志，不回给调用方（含收件人邮箱、文件路径等）
            String summary = monthlyReportScheduler.runForDate(sendDate);
            log.info("[月度报表] 手动触发执行结果：\n{}", summary);
            return "月度报表（" + sendDate.minusMonths(1).format(MTF) + "）已触发，执行明细见服务端日志";
        } catch (Exception e) {
            log.error("[月度报表] 手动触发异常", e);
            return "月度报表执行异常，请查看服务端日志";
        }
    }

    /** 常量时间比较，避免令牌被逐字符试探 */
    private static boolean constantTimeEquals(String a, String b) {
        byte[] x = a.getBytes(StandardCharsets.UTF_8);
        byte[] y = b.getBytes(StandardCharsets.UTF_8);
        return MessageDigest.isEqual(x, y);
    }
}