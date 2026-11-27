package com.company.demo.common.report;

import java.util.ArrayList;
import java.util.List;

/**
 * 벤치마크 리포트용 마크다운 표. 콘솔(고정폭 글꼴)에서도 열이 맞도록 한글을 2칸으로 계산해 패딩한다.
 * 첫 열은 왼쪽 정렬, 나머지 열은 오른쪽 정렬한다.
 */
public final class TextTable {
    private final String[] header;
    private final List<String[]> rows = new ArrayList<>();

    public TextTable(String... header) {
        this.header = header;
    }

    public TextTable row(String... cells) {
        if (cells.length != header.length) {
            throw new IllegalArgumentException("열 수가 다름: header " + header.length + ", row " + cells.length);
        }
        rows.add(cells);
        return this;
    }

    public String render() {
        int[] widths = new int[header.length];
        for (int c = 0; c < header.length; c++) {
            widths[c] = Math.max(3, displayWidth(header[c]));
            for (String[] row : rows) widths[c] = Math.max(widths[c], displayWidth(row[c]));
        }
        StringBuilder sb = new StringBuilder();
        appendLine(sb, header, widths);
        sb.append('|');
        for (int c = 0; c < header.length; c++) {
            String dashes = "-".repeat(widths[c] + 1);
            sb.append(c == 0 ? ":" + dashes : dashes + ":").append('|');
        }
        sb.append('\n');
        for (String[] row : rows) appendLine(sb, row, widths);
        return sb.toString();
    }

    private static void appendLine(StringBuilder sb, String[] cells, int[] widths) {
        sb.append('|');
        for (int c = 0; c < cells.length; c++) {
            String pad = " ".repeat(widths[c] - displayWidth(cells[c]));
            sb.append(' ').append(c == 0 ? cells[c] + pad : pad + cells[c]).append(" |");
        }
        sb.append('\n');
    }

    private static int displayWidth(String s) {
        return s.codePoints().map(cp ->
                (cp >= 0x1100 && cp <= 0x115F) || (cp >= 0x2E80 && cp <= 0xA4CF)
                        || (cp >= 0xAC00 && cp <= 0xD7A3) || (cp >= 0xF900 && cp <= 0xFAFF)
                        || (cp >= 0xFF00 && cp <= 0xFF60) ? 2 : 1).sum();
    }
}
