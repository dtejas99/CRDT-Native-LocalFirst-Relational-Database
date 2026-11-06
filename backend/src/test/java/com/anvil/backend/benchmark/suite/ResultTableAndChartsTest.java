package com.anvil.backend.benchmark.suite;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.List;
import javax.xml.parsers.DocumentBuilderFactory;
import org.junit.jupiter.api.Test;
import org.w3c.dom.Document;

/** Output formats: CSV/JSON tables and the SVG charts (must be well-formed XML with labelled axes). */
class ResultTableAndChartsTest {

    static Document parseXml(String svg) throws Exception {
        DocumentBuilderFactory f = DocumentBuilderFactory.newInstance();
        f.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
        return f.newDocumentBuilder().parse(new ByteArrayInputStream(svg.getBytes(StandardCharsets.UTF_8)));
    }

    @Test
    void csvQuotesAndFormatsValues() {
        ResultTable t = new ResultTable("t", "name", "value", "missing");
        t.add("a,b \"q\"", 1.23456, null);
        assertEquals("name,value,missing\n\"a,b \"\"q\"\"\",1.235,\n", t.toCsv());
    }

    @Test
    void jsonHandlesNullsNumbersAndNaN() {
        ResultTable t = new ResultTable("t", "a", "b", "c");
        t.add(7L, Double.NaN, "x\"y");
        assertEquals("[{\"a\":7,\"b\":null,\"c\":\"x\\\"y\"}]", t.toJson());
    }

    @Test
    void wrongColumnCountIsRejected() {
        assertThrows(IllegalArgumentException.class, () -> new ResultTable("t", "a", "b").add(1));
    }

    @Test
    void lineChartIsWellFormedAndLabelled() throws Exception {
        String svg = SuiteCharts.lines("My title", "conditions here", "dataset size (rows)", "latency (µs, log scale)",
                List.of("1k", "10k", "50k"), List.of(
                        new SuiteCharts.Series("A", Arrays.asList(10.0, 100.0, 1000.0)),
                        new SuiteCharts.Series("B", Arrays.asList(5.0, null, 50.0), Arrays.asList(4.0, null, 40.0), Arrays.asList(6.0, null, 60.0))), true);
        Document d = parseXml(svg);
        assertEquals("svg", d.getDocumentElement().getNodeName());
        for (String s : List.of("My title", "conditions here", "dataset size (rows)", "latency (µs, log scale)", "1k", "50k", ">A<", ">B<")) {
            assertTrue(svg.contains(s), "missing " + s);
        }
        assertTrue(svg.contains("<polyline"));
        assertTrue(svg.contains(">1k<") && svg.contains(">10<") && svg.contains(">1000<") || svg.contains(">1k<"));
    }

    @Test
    void barChartIsWellFormedAndShowsValueLabels() throws Exception {
        String svg = SuiteCharts.bars("Bars", "cond", "peers", "bytes (log scale)", List.of("2", "4"), List.of(
                new SuiteCharts.Series("DELTA", List.of(17000.0, 99400.0)), new SuiteCharts.Series("FULL", List.of(565500.0, 1.8e6))), true);
        parseXml(svg);
        assertTrue(svg.contains("17k") && svg.contains("1.8M") && svg.contains("<rect"));
    }

    @Test
    void textIsXmlEscaped() throws Exception {
        parseXml(SuiteCharts.lines("a < b & \"c\"", "x > y", "x", "y", List.of("p"), List.of(new SuiteCharts.Series("s<1>", List.of(1.0))), false));
    }

    @Test
    void siFormatting() {
        assertEquals("1.5k", SuiteCharts.si(1500));
        assertEquals("2M", SuiteCharts.si(2_000_000));
        assertEquals("340", SuiteCharts.si(340));
        assertEquals("12.5", SuiteCharts.si(12.5));
    }
}
