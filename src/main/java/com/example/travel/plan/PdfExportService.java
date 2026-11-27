package com.example.travel.plan;

import com.example.travel.plan.TravelModels.*;
import com.openhtmltopdf.pdfboxout.PdfRendererBuilder;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.rendering.PDFRenderer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import javax.imageio.ImageIO;
import java.awt.*;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/**
 * 行程单 PDF/PNG 导出：复刻前端行程单的米白+金色排版
 * openhtmltopdf HTML渲染PDF，PDFBox 渲染PDF为长图PNG
 */
@Service
public class PdfExportService {
    private static final Logger log = LoggerFactory.getLogger(PdfExportService.class);
    private static final String FONT_FAMILY = "trip";

    /**
     * 配置字体目录，可在application.yml配置：pdf.font.paths
     * Windows示例: C:/Windows/Fonts
     * Linux示例: /usr/share/fonts, /usr/local/fonts
     */
    @Value("${pdf.font.paths:C:/Windows/Fonts,/usr/share/fonts}")
    private List<String> fontSearchPaths;

    /**
     * 渲染PDF二进制
     */
    public byte[] render(PlanDetail detail) {
        String html = buildHtml(detail);
        return htmlToPdf(html);
    }

    /**
     * PDF转纵向拼接长PNG
     */
    public byte[] renderPng(PlanDetail detail) {
        byte[] pdfBytes = render(detail);
        try (PDDocument doc = PDDocument.load(pdfBytes)) {
            PDFRenderer renderer = new PDFRenderer(doc);
            List<BufferedImage> pageImages = new ArrayList<>();
            int totalWidth = 0;
            int totalHeight = 0;
            float scale = 2.0f;

            for (int i = 0; i < doc.getNumberOfPages(); i++) {
                BufferedImage img = renderer.renderImage(i, scale);
                pageImages.add(img);
                totalWidth = Math.max(totalWidth, img.getWidth());
                totalHeight += img.getHeight();
            }

            BufferedImage stitched = new BufferedImage(totalWidth, totalHeight, BufferedImage.TYPE_INT_RGB);
            Graphics2D g = stitched.createGraphics();
            try {
                g.setColor(Color.WHITE);
                g.fillRect(0, 0, totalWidth, totalHeight);
                int y = 0;
                for (BufferedImage img : pageImages) {
                    g.drawImage(img, 0, y, null);
                    y += img.getHeight();
                }
            } finally {
                g.dispose();
            }
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            ImageIO.write(stitched, "png", out);
            return out.toByteArray();
        } catch (Exception e) {
            log.error("行程单PNG生成失败", e);
            throw new IllegalStateException("行程单PNG生成失败:" + e.getMessage(), e);
        }
    }

    private String buildHtml(PlanDetail detail) {
        TravelPlan plan = detail.plan();
        GenerateRequest request = detail.request();
        if (request == null) {
            request = new GenerateRequest(
                    "目的地", LocalDate.now(), 1, 1, "适中",
                    List.of(), "PUBLIC", "PUBLIC", "", null, null
            );
        }
        String destination = esc(request.destination());

        PlanBudget.Summary sum = PlanBudget.of(plan);
        List<List<String>> cats = new ArrayList<>();
        cats.add(List.of("交通", money(sum.transport())));
        cats.add(List.of("游玩·门票", money(sum.tickets())));
        cats.add(List.of("餐饮", money(sum.food())));
        if (sum.lodging() > 0) {
            cats.add(List.of("住宿·" + sum.nights() + "晚", money(sum.lodging())));
        }
        int budgetTotal = sum.total();
        StringBuilder budgetSb = new StringBuilder();
        for (List<String> c : cats) {
            budgetSb.append("<span class=\"pill\">")
                    .append(esc(c.get(0)))
                    .append(" <b>").append(c.get(1)).append("</b></span>");
        }

        StringBuilder daysSb = new StringBuilder();
        for (DayPlan day : plan.days()) {
            StringBuilder itemsSb = new StringBuilder();
            Accommodation acc = day.accommodation();
            if (acc != null) {
                boolean checkout = notBlank(acc.note()) && acc.note().contains("退房");
                itemsSb.append("<li class=\"item stay\"><span class=\"label\">酒店</span><div class=\"body\">")
                        .append("<div class=\"head\"><b>").append(esc(acc.name())).append("</b><span>")
                        .append(checkout ? "昨晚入住 · 今日退房" : "今晚入住");
                if (nz(acc.pricePerNight()) > 0) {
                    itemsSb.append(" · ").append(money(acc.pricePerNight())).append("/晚");
                }
                itemsSb.append("</span></div>");
                if (notBlank(acc.address())) {
                    itemsSb.append("<p class=\"addr\">⌖ ").append(esc(acc.address())).append("</p>");
                }
                if (notBlank(acc.rating())) {
                    itemsSb.append("<p>高德评分 ").append(esc(acc.rating())).append("</p>");
                }
                itemsSb.append("</div></li>");
            }

            int index = 0;
            for (Activity a : day.activities()) {
                boolean meal = a.type() != null && a.type().matches(".*(餐|下午茶|夜宵|美食).*");
                String label = meal ? mealLabel(a) : "景点 " + (++index);
                String span = nz(a.estimatedCost()) > 0 ? money(a.estimatedCost()) : "";
                itemsSb.append("<li class=\"item").append(meal ? " meal" : "").append("\"><span class=\"label\">")
                        .append(label)
                        .append("</span><div class=\"body\"><div class=\"head\"><b>").append(esc(a.placeName()))
                        .append("</b>");
                if (!span.isEmpty()) {
                    itemsSb.append("<span>").append(esc(span)).append("</span>");
                }
                itemsSb.append("</div>");
                if (notBlank(a.address())) {
                    itemsSb.append("<p class=\"addr\">⌖ ").append(esc(a.address())).append("</p>");
                }
                if (notBlank(a.reason())) {
                    itemsSb.append("<p>").append(esc(a.reason())).append("</p>");
                }
                if (notBlank(a.tips())) {
                    itemsSb.append("<p class=\"tip\">◇ ").append(esc(a.tips())).append("</p>");
                }
                TransportAdvice leg = a.transportFromPrevious();
                if (leg != null) {
                    itemsSb.append("<p class=\"leg\">➤ ").append(esc(leg.mode())).append(" · ").append(esc(leg.description()));
                    if (nz(leg.estimatedCost()) > 0) {
                        itemsSb.append(" · ").append(money(leg.estimatedCost()));
                    } else {
                        itemsSb.append(" · 免费");
                    }
                    itemsSb.append("</p>");
                }
                itemsSb.append("</div></li>");
            }

            String weather = "";
            if (day.weather() != null) {
                weather = nz2(day.weather().dayWeather()) + " "
                        + nz2(day.weather().minTemperature()) + "~" + nz2(day.weather().maxTemperature()) + "℃";
            }
            daysSb.append("<section><header><b>DAY ").append(day.day()).append("</b><span>")
                    .append(esc(day.date()))
                    .append("</span><h2>").append(esc(day.theme())).append("</h2><i>").append(esc(weather)).append("</i></header><ul>")
                    .append(itemsSb).append("</ul><p class=\"day-cost\">当日合计 ").append(money(nz(day.dailyCost())));
            if (request.travelers() > 0) {
                // dailyCost 已按人数放大，是「N 人合计」而非人均；避免写成「/ N 人」被误读为除法
                daysSb.append("（").append(request.travelers()).append("人合计）");
            }
            daysSb.append("</p></section>");
        }

        StringBuilder notesSb = new StringBuilder();
        if (plan.notes() != null && !plan.notes().isEmpty()) {
            notesSb.append("<div class=\"notes\"><h3>出行提醒</h3><ol>");
            for (String n : plan.notes()) {
                notesSb.append("<li>").append(esc(n)).append("</li>");
            }
            notesSb.append("</ol></div>");
        }

        String endDate = "";
        if (request.startDate() != null) {
            try {
                endDate = request.startDate().plusDays(plan.days().size() - 1L).toString();
            } catch (Exception e) {
                log.warn("计算结束日期异常", e);
            }
        }

        int totalCost = budgetTotal > 0 ? budgetTotal : nz(plan.estimatedTotalCost());

        return "<!DOCTYPE html><html lang=\"zh-CN\"><head><meta charset=\"utf-8\"/><title>" + destination + " · 行程单</title><style>"
                + "@page{size:210mm 297mm;margin:14mm 12mm;}"
                + "*{box-sizing:border-box}"
                + "body{margin:0;color:#20231f;font-family:'trip',system-ui,sans-serif;font-size:12.5px;line-height:1.7}"
                + ".hero{border-bottom:2px solid #c6a76a;padding-bottom:16px;margin-bottom:20px}"
                + ".hero small{letter-spacing:3px;color:#b49a66;font-size:9px}"
                + ".hero h1{font-size:26px;font-weight:700;margin:6px 0 4px;color:#1c1f1b}"
                + ".hero .meta{color:#6c716b;font-size:11px;margin:0}"
                + ".hero .summary{margin:8px 0 0;color:#3d423d;font-size:12px}"
                + ".budget{margin-bottom:22px}"
                + ".pill{display:inline-block;border:1px solid #d9d2c2;background:#fffdf8;border-radius:99px;padding:2px 12px;font-size:11px;color:#5b5f58;margin:0 6px 6px 0}"
                + ".pill b{color:#20231f}"
                + ".pill.total{background:#c6a76a;border-color:#c6a76a;color:#fff}.pill.total b{color:#fff}"
                + "section{background:#fffdf8;border:1px solid #e3dcc9;border-radius:8px;padding:14px 16px;margin-bottom:14px}"
                + "section header{border-bottom:1px dashed #d9d2c2;padding-bottom:8px;margin-bottom:10px;page-break-after:avoid}"
                + "section header b{color:#c6a76a;font-size:12px;letter-spacing:1px}"
                + "section header span{color:#8b8f88;font-size:10px;margin-left:6px}"
                + "section header h2{font-size:15px;margin:4px 0 0;color:#1c1f1b}"
                + "section header i{font-style:normal;color:#8b8f88;font-size:10px}"
                + "ul{list-style:none;margin:0;padding:0}"
                + ".item{padding:8px 0;border-bottom:1px dashed #ece6d6;page-break-inside:avoid;break-inside:avoid-page}"
                + ".item:last-child{border-bottom:0}"
                + ".label{display:inline-block;text-align:center;background:#f3ead6;color:#8a6f3c;border-radius:4px;padding:1px 8px;font-size:10px;font-weight:700;margin-right:8px}"
                + ".item.meal .label{background:#eef1ea;color:#5d6a54}"
                + ".item.stay .label{background:#2c2f2c;color:#e8d9b0}"
                + ".head b{font-size:13px;color:#1c1f1b}"
                + ".head span{color:#8b8f88;font-size:10px;margin-left:8px}"
                + ".body p{margin:3px 0 0;font-size:11.5px;color:#4a4e48}"
                + ".body p.addr{color:#7c807a}"
                + ".body p.tip{color:#94742e}"
                + ".body p.leg{color:#5b5f58;background:#f5f1e6;border-radius:4px;padding:2px 8px;font-size:10.5px}"
                + ".day-cost{margin:8px 0 0;text-align:right;font-size:10px;color:#8b8f88}"
                + ".notes{background:#fffdf8;border:1px solid #e3dcc9;border-radius:8px;padding:14px 16px}"
                + ".notes h3{margin:0 0 6px;font-size:13px;color:#1c1f1b}"
                + ".notes ol{margin:0;padding-left:18px;font-size:11.5px;color:#4a4e48}"
                + ".foot{margin-top:18px;text-align:center;color:#a0a49d;font-size:9px}"
                + "</style></head><body>"
                + "<div class=\"hero\"><small>TRAVEL ITINERARY</small><h1>" + destination + "</h1>"
                + "<p class=\"meta\">" + esc(request.startDate() == null ? "" : request.startDate().toString()) + " — " + esc(endDate) + " · " + plan.days().size() + " 天"
                + (request.travelers() > 0 ? " · " + request.travelers() + " 人同行" : "")
                + (notBlank(request.pace()) ? " · " + esc(request.pace()) + "节奏" : "") + "</p>"
                + (notBlank(plan.summary()) ? "<p class=\"summary\">" + esc(plan.summary()) + "</p>" : "")
                + "</div>"
                + "<div class=\"budget\">" + budgetSb + "<span class=\"pill total\">预计总计 <b>" + money(totalCost) + "</b></span></div>"
                + daysSb + notesSb
                + "<p class=\"foot\">由 TripWise 生成 · 地点与距离数据来自高德开放平台 · 费用为估算值，以实际为准 · "
                + LocalDate.now() + "</p>"
                + "</body></html>";
    }

    private String mealLabel(Activity a) {
        String type = a.type() == null ? "" : a.type();
        if (type.contains("早")) return "早餐";
        if (type.contains("晚") || type.contains("夜宵")) return "晚餐";
        if (type.contains("午")) return "午餐";
        int hour = 9;
        try {
            String s = notBlank(a.startTime()) ? a.startTime() : "09:00";
            hour = Integer.parseInt(s.split(":")[0]);
        } catch (Exception ignored) {
        }
        if (hour < 11) return "早餐";
        else if (hour < 16) return "午餐";
        else return "晚餐";
    }

    private byte[] htmlToPdf(String html) {
        try (ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            PdfRendererBuilder builder = new PdfRendererBuilder();
            builder.useFastMode();
            // 注册字体：regular / bold
            findAndRegisterFont(builder, "Deng.ttf", FONT_FAMILY, 400);
            findAndRegisterFont(builder, "Dengb.ttf", FONT_FAMILY, 700);
            findAndRegisterFont(builder, "simhei.ttf", FONT_FAMILY, 400);
            builder.withHtmlContent(html, null);
            builder.toStream(out);
            builder.run();
            return out.toByteArray();
        } catch (Exception e) {
            log.error("行程单PDF生成失败", e);
            throw new IllegalStateException("行程单PDF生成失败:" + e.getMessage(), e);
        }
    }

    /**
     * 在配置的字体目录里查找字体文件并注册，支持字重
     */
    private void findAndRegisterFont(PdfRendererBuilder builder, String fontFileName, String family, int weight) {
        for (String path : fontSearchPaths) {
            File dir = new File(path);
            if (!dir.exists() || !dir.isDirectory()) continue;
            File fontFile = new File(dir, fontFileName);
            if (fontFile.exists()) {
                builder.useFont(fontFile, family);
                log.info("加载字体成功: {} -> {} weight={}", fontFile.getAbsolutePath(), family, weight);
                return;
            }
        }
        log.warn("字体 {} 在搜索路径下未找到", fontFileName);
    }

    // ============ util ============
    private static String esc(String s) {
        if (s == null) return "";
        return s.replace("&", "&amp;")
                .replace("<", "&lt;")
                .replace(">", "&gt;")
                .replace("\"", "&quot;")
                .replace("'", "&#39;");
    }

    private static String money(int v) {
        return "¥" + String.format("%,d", v);
    }

    private static int nz(Integer v) {
        return Objects.requireNonNullElse(v, 0);
    }

    private static String nz2(String v) {
        return Objects.requireNonNullElse(v, "");
    }

    private static boolean notBlank(String v) {
        return v != null && !v.isBlank();
    }
}