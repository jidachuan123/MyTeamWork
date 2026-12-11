package com.demo.provider.report;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * 月度统计报表自动推送 —— 2026-12-11 新建。
 *
 * <p>背景：每月 1 号发完当日日报后，需要人工改 application.yml / application-sd3.yml /
 * application-sd4.yml 的 use-fixed-date 和 6 个日期，再重启工程手动发送上个月的月报。
 * 本类把这件事自动化：每月 1 号固定时间自动按「上个月」发三套月报，不再需要人工改配置重启。
 *
 * <p>日期规则（以发送日 = 当月 1 号计算，例：2026-12-01）：
 * <pre>
 *   本期      = 上个月整月         2026-11-01 ~ 2026-11-30
 *   环比对期  = 上上个月整月       2026-10-01 ~ 2026-10-31
 *   同比对期  = 去年上个月整月     2025-11-01 ~ 2025-11-30
 * </pre>
 * 完全对应人工改配置时的口径。
 *
 * <p>★ 与日报调度器互不干扰：
 * <ul>
 *   <li>日报（SalesDailyReportScheduler / Sd3 / Sd4）逻辑一行不改；</li>
 *   <li>本类只借用它们的「报表服务」（截图 + 邮件 + 企微），参数自己算；</li>
 *   <li>发送对象（收件人、企微 webhook、截图任务/机构）仍读取各自 yml 的推送配置，
 *       所以你在 yml 里改收件人/机构，月报也会跟着变。</li>
 * </ul>
 *
 * <p>★ 默认关闭（enabled=false）。确认无误后在外部 config 里打开：
 * <pre>
 * report:
 *   monthly:
 *     enabled: true
 *     cron: "0 35 8 1 * ?"     # 每月 1 号 08:35（日报 08:20/08:22/08:24 之后）
 * </pre>
 *
 * <p>手动触发（调试/补发）：GET /provider/sales/monthly/trigger?date=2026-12-01
 * 或带 month=2026-11 指定要发的那个月。
 */
@Component
public class MonthlyReportScheduler {

    private static final Logger log = LoggerFactory.getLogger(MonthlyReportScheduler.class);
    private static final DateTimeFormatter DTF = DateTimeFormatter.ofPattern("yyyy-MM-dd");

    @Autowired
    private SalesDailyReportService salesDailyReportService;

    @Autowired
    private SalesDetail2ReportService salesDetail2ReportService;

    @Autowired
    private SalesDetail3ReportService salesDetail3ReportService;

    @Autowired
    private SalesDetail4ReportService salesDetail4ReportService;

    @Autowired
    private ReportDailyProperties dailyProps;

    @Autowired
    private Sd3Properties sd3Props;

    @Autowired
    private Sd4Properties sd4Props;

    @Autowired
    private WeComBotService weComBotService;

    /** 月度任务开关（默认关闭，需在配置中显式打开） */
    @Value("${report.monthly.enabled:false}")
    private boolean enabled;

    /** 月度 cron（默认每月 1 号 08:35） */
    @Value("${report.monthly.cron:0 35 8 1 * ?}")
    private String cron;

    @Scheduled(cron = "${report.monthly.cron:0 35 8 1 * ?}")
    public void scheduledRun() {
        if (!enabled) {
            log.debug("[月度报表] report.monthly.enabled=false，跳过定时任务");
            return;
        }
        log.info("[月度报表] 定时任务触发（cron={}）", cron);
        try {
            String summary = runForDate(LocalDate.now());
            log.info("[月度报表] 定时任务执行结果：\n{}", summary);
        } catch (Exception e) {
            log.error("[月度报表] 定时任务异常", e);
        }
    }

    /**
     * 按「发送日」执行月度报表：自动取上个月/上上个月/去年同月作为 6 个日期。
     *
     * @param sendDate 发送日（通常是当月 1 号；用哪一天都能算，会取它所在月的「上个月」）
     * @return 可读执行摘要
     */
    public String runForDate(LocalDate sendDate) {
        LocalDate curStart = sendDate.minusMonths(1).withDayOfMonth(1);          // 上个月第一天
        LocalDate curEnd   = sendDate.withDayOfMonth(1).minusDays(1);            // 上个月最后一天
        LocalDate cmpStart = sendDate.minusMonths(2).withDayOfMonth(1);          // 上上个月第一天
        LocalDate cmpEnd   = sendDate.minusMonths(1).withDayOfMonth(1).minusDays(1); // 上上个月最后一天
        LocalDate yoyStart = sendDate.minusYears(1).minusMonths(1).withDayOfMonth(1);
        LocalDate yoyEnd   = sendDate.minusYears(1).withDayOfMonth(1).minusDays(1);

        String curS = curStart.format(DTF), curE = curEnd.format(DTF);
        String cmpS = cmpStart.format(DTF), cmpE = cmpEnd.format(DTF);
        String yoyS = yoyStart.format(DTF), yoyE = yoyEnd.format(DTF);

        StringBuilder sb = new StringBuilder();
        sb.append("[月度报表] 发送日 ").append(sendDate.format(DTF)).append("\n")
          .append("  本期 ").append(curS).append(" ~ ").append(curE).append("\n")
          .append("  环比 ").append(cmpS).append(" ~ ").append(cmpE).append("\n")
          .append("  同比 ").append(yoyS).append(" ~ ").append(yoyE).append("\n");

        // ===== 1. SD1 + SD2（按 report.daily 的 main / secondary 两组截图任务）=====
        // 月度模式与固定日期模式口径一致：SD2 不输出「当日库存金额」列（库存是实时快照）
        sb.append(sendSd1Sd2(curS, curE, cmpS, cmpE, yoyS, yoyE));

        // ===== 2. SD3 线上销售（按 sd3.screenshots 逐个机构）=====
        sb.append(sendSd3(curS, curE));

        // ===== 3. SD4 配送调拨 =====
        sb.append(sendSd4(curS, curE, cmpS, cmpE, yoyS, yoyE));

        sb.append("[月度报表] 执行完成");
        return sb.toString();
    }

    // ==================== SD1 / SD2 ====================
    private String sendSd1Sd2(String curS, String curE, String cmpS, String cmpE, String yoyS, String yoyE) {
        StringBuilder sb = new StringBuilder();
        sb.append("---- SD1/SD2 ----\n");
        sendDailyGroup(dailyProps.getMain(), "主邮件", curS, curE, cmpS, cmpE, yoyS, yoyE, sb);
        sendDailyGroup(dailyProps.getSecondary(), "副邮件", curS, curE, cmpS, cmpE, yoyS, yoyE, sb);
        return sb.toString();
    }

    private void sendDailyGroup(ReportDailyProperties.MailGroup group, String groupName,
                                String curS, String curE, String cmpS, String cmpE,
                                String yoyS, String yoyE, StringBuilder sb) {
        if (group == null || group.getScreenshots() == null || group.getScreenshots().isEmpty()) {
            sb.append(groupName).append("：未配置截图列表，跳过\n");
            return;
        }
        String recipient = group.getMailTo() == null ? "" : group.getMailTo().trim();
        boolean hideStock = true;   // 月度历史报表：不输出实时库存列（与 use-fixed-date=true 一致）

        List<String> pngs = new ArrayList<>();
        StringBuilder desc = new StringBuilder();
        for (ReportDailyProperties.ScreenshotTask task : group.getScreenshots()) {
            String type = task.getType() == null ? "sd1" : task.getType().trim().toLowerCase();
            String orgCode = task.getOrgCode() == null ? "" : task.getOrgCode().trim();
            String tag = task.getTag() == null ? "" : task.getTag().trim();
            String unionStockCodes = task.getUnionStockCodes() == null ? "" : task.getUnionStockCodes().trim();
            String label = ("sd2".equals(type) ? "销售详情2" : "销售详情1") + (orgCode.isEmpty() ? "" : "(" + orgCode + ")");
            try {
                DailyReportParam req = new DailyReportParam();
                req.setOrgCode(orgCode);
                req.setDeptLevels("sd2".equals(type) ? "" : "3");
                req.setDepartment("");
                req.setStartDate(curS);
                req.setEndDate(curE);
                req.setCmpStartDate(cmpS);
                req.setCmpEndDate(cmpE);
                req.setYoyStartDate(yoyS);
                req.setYoyEndDate(yoyE);

                String png;
                if ("sd2".equals(type)) {
                    png = salesDetail2ReportService.generateDailyReport(req, tag, unionStockCodes, hideStock);
                } else {
                    png = salesDailyReportService.generateDailyReport(req, tag);
                }
                if (png != null) {
                    pngs.add(png);
                    sb.append(label).append(" 截图成功：").append(png).append("\n");
                } else {
                    sb.append(label).append(" 截图失败\n");
                }
                if (desc.length() > 0) {
                    desc.append(" + ");
                }
                desc.append(label);
            } catch (Exception e) {
                sb.append(label).append(" 生成异常：").append(e.getMessage()).append("\n");
                log.error("[月度报表] {} {} 生成异常", groupName, label, e);
            }
        }
        if (pngs.isEmpty()) {
            sb.append(groupName).append("：无截图生成，跳过发送\n");
            return;
        }

        // 邮件（主题/文件名用本期结束日期 = 上个月最后一天）
        if (!recipient.isEmpty()) {
            try {
                String r = salesDailyReportService.sendMail(curE, pngs, recipient, desc.toString() + "（月报）");
                sb.append(groupName).append(" 邮件(").append(recipient).append(")：").append(r.trim()).append("\n");
            } catch (Exception e) {
                sb.append(groupName).append(" 邮件异常：").append(e.getMessage()).append("\n");
                log.error("[月度报表] {} 邮件异常", groupName, e);
            }
        } else {
            sb.append(groupName).append("：未配置 mail-to，跳过邮件\n");
        }

        // 企微
        String webhook = group.getWecomWebhook() == null ? "" : group.getWecomWebhook().trim();
        if (!webhook.isEmpty()) {
            String digest = buildDailyDigest(group, curS, curE, cmpS, cmpE, yoyS, yoyE, desc.toString());
            try {
                String r = weComBotService.sendReport(webhook, digest, pngs);
                sb.append(groupName).append(" 企微：").append(r.trim()).append("\n");
            } catch (Exception e) {
                sb.append(groupName).append(" 企微异常：").append(e.getMessage()).append("\n");
                log.error("[月度报表] {} 企微异常", groupName, e);
            }
        }
    }

    private String buildDailyDigest(ReportDailyProperties.MailGroup group,
                                    String curS, String curE, String cmpS, String cmpE,
                                    String yoyS, String yoyE, String range) {
        String tpl = group.getWecomDigest() == null ? "" : group.getWecomDigest();
        if (!tpl.trim().isEmpty()) {
            return tpl.replace("{date}", curE)
                      .replace("{cur}", curS + " ~ " + curE)
                      .replace("{cmp}", cmpS + " ~ " + cmpE)
                      .replace("{yoy}", yoyS + " ~ " + yoyE)
                      .replace("{range}", range);
        }
        return "月度销售报表 " + curE + "\n"
                + "报表范围：" + range + "\n"
                + "本期：" + curS + " ~ " + curE + "\n"
                + "环比：" + cmpS + " ~ " + cmpE + "\n"
                + "同比：" + yoyS + " ~ " + yoyE;
    }

    // ==================== SD3 ====================
    private String sendSd3(String curS, String curE) {
        StringBuilder sb = new StringBuilder();
        sb.append("---- SD3 线上销售 ----\n");
        String chnl = sd3Props.getChnl() == null ? "" : sd3Props.getChnl().trim();
        String orderNo = sd3Props.getOrderNo() == null ? "" : sd3Props.getOrderNo().trim();

        List<Sd3Properties.ScreenshotTask> tasks = sd3Props.getScreenshots();
        if (tasks == null || tasks.isEmpty()) {
            String org = sd3Props.getOrgCode() == null ? "" : sd3Props.getOrgCode().trim();
            Sd3Properties.ScreenshotTask t = new Sd3Properties.ScreenshotTask();
            t.setOrgCode(org);
            tasks = Collections.singletonList(t);
        }

        List<String> pngs = new ArrayList<>();
        List<String> orgList = new ArrayList<>();
        StringBuilder desc = new StringBuilder();
        for (Sd3Properties.ScreenshotTask task : tasks) {
            String org = task.getOrgCode() == null ? "" : task.getOrgCode().trim();
            String tag = task.getTag() == null ? "" : task.getTag().trim();
            String title = task.getTitle() == null ? "" : task.getTitle().trim();
            String totalLabel = task.getTotalLabel() == null ? "" : task.getTotalLabel().trim();
            String label = "销售详情3" + (org.isEmpty() ? "" : "(" + org + ")");
            if (!org.isEmpty()) {
                orgList.add(org);
            }
            try {
                String png = salesDetail3ReportService.generateReport(curS, curE, org, chnl, orderNo, tag, title, totalLabel);
                if (png != null) {
                    pngs.add(png);
                    sb.append(label).append(" 截图成功：").append(png).append("\n");
                } else {
                    sb.append(label).append(" 截图失败\n");
                }
                if (desc.length() > 0) {
                    desc.append(" + ");
                }
                desc.append(label);
            } catch (Exception e) {
                sb.append(label).append(" 生成异常：").append(e.getMessage()).append("\n");
                log.error("[月度报表] SD3 {} 生成异常", label, e);
            }
        }
        if (pngs.isEmpty()) {
            sb.append("SD3：无截图生成，跳过发送\n");
            return sb.toString();
        }

        String mailTo = sd3Props.getMailTo() == null ? "" : sd3Props.getMailTo().trim();
        if (!mailTo.isEmpty()) {
            try {
                String r = salesDailyReportService.sendMail(curE, pngs, mailTo, desc.toString() + "（月报）");
                sb.append("SD3 邮件(").append(mailTo).append(")：").append(r.trim()).append("\n");
            } catch (Exception e) {
                sb.append("SD3 邮件异常：").append(e.getMessage()).append("\n");
                log.error("[月度报表] SD3 邮件异常", e);
            }
        }

        String webhook = sd3Props.getWecomWebhook() == null ? "" : sd3Props.getWecomWebhook().trim();
        if (!webhook.isEmpty()) {
            String orgText = orgList.isEmpty() ? "全部机构" : String.join(", ", orgList);
            String chnlText = chnl.isEmpty() ? "全部渠道" : chnl;
            String tpl = sd3Props.getWecomDigest() == null ? "" : sd3Props.getWecomDigest();
            String digest = tpl.trim().isEmpty()
                    ? "月度线上销售报表 " + curE + "\n本期：" + curS + " ~ " + curE + "\n机构：" + orgText + "\n渠道：" + chnlText
                    : tpl.replace("{date}", curE).replace("{org}", orgText).replace("{chnl}", chnlText);
            try {
                String r = weComBotService.sendReport(webhook, digest, pngs);
                sb.append("SD3 企微：").append(r.trim()).append("\n");
            } catch (Exception e) {
                sb.append("SD3 企微异常：").append(e.getMessage()).append("\n");
                log.error("[月度报表] SD3 企微异常", e);
            }
        }
        return sb.toString();
    }

    // ==================== SD4 ====================
    private String sendSd4(String curS, String curE, String cmpS, String cmpE, String yoyS, String yoyE) {
        StringBuilder sb = new StringBuilder();
        sb.append("---- SD4 配送调拨 ----\n");
        String outOrg = sd4Props.getOutOrgCodes() == null ? "" : sd4Props.getOutOrgCodes().trim();
        try {
            String png = salesDetail4ReportService.generateReport(curS, curE, cmpS, cmpE, yoyS, yoyE, outOrg, null);
            if (png == null) {
                sb.append("SD4：截图失败，跳过发送\n");
                return sb.toString();
            }
            sb.append("SD4 截图成功：").append(png).append("\n");

            List<String> pngs = Collections.singletonList(png);
            String desc = "配送调拨汇总表" + (outOrg.isEmpty() ? "" : "(" + outOrg + ")") + "（月报）";

            String mailTo = sd4Props.getMailTo() == null ? "" : sd4Props.getMailTo().trim();
            if (!mailTo.isEmpty()) {
                try {
                    String r = salesDailyReportService.sendMail(curE, pngs, mailTo, desc);
                    sb.append("SD4 邮件(").append(mailTo).append(")：").append(r.trim()).append("\n");
                } catch (Exception e) {
                    sb.append("SD4 邮件异常：").append(e.getMessage()).append("\n");
                    log.error("[月度报表] SD4 邮件异常", e);
                }
            }

            String webhook = sd4Props.getWecomWebhook() == null ? "" : sd4Props.getWecomWebhook().trim();
            if (!webhook.isEmpty()) {
                String orgText = outOrg.isEmpty() ? "全部机构" : outOrg;
                String tpl = sd4Props.getWecomDigest() == null ? "" : sd4Props.getWecomDigest();
                String digest = tpl.trim().isEmpty()
                        ? "月度配送调拨汇总报表 " + curE + "\n记账：" + curS + " ~ " + curE
                          + "\n环比：" + cmpS + " ~ " + cmpE + "\n同比：" + yoyS + " ~ " + yoyE + "\n发货机构：" + orgText
                        : tpl.replace("{date}", curE)
                             .replace("{accRange}", curS + " ~ " + curE)
                             .replace("{cmpRange}", cmpS + " ~ " + cmpE)
                             .replace("{yoyRange}", yoyS + " ~ " + yoyE)
                             .replace("{org}", orgText);
                try {
                    String r = weComBotService.sendReport(webhook, digest, pngs);
                    sb.append("SD4 企微：").append(r.trim()).append("\n");
                } catch (Exception e) {
                    sb.append("SD4 企微异常：").append(e.getMessage()).append("\n");
                    log.error("[月度报表] SD4 企微异常", e);
                }
            }
        } catch (Exception e) {
            sb.append("SD4 生成异常：").append(e.getMessage()).append("\n");
            log.error("[月度报表] SD4 生成异常", e);
        }
        return sb.toString();
    }
}