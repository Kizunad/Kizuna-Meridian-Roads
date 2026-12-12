package dev.kizuna.meridian.roads.plan;

import static org.junit.Assert.assertEquals;

import org.junit.Test;

public final class WordingTest {
    @Test
    public void bearingAndPaces() {
        assertEquals("东南", Wording.bearing(0, 0, 707, 707));
        assertEquals("北", Wording.bearing(0, 0, 0, -850));
        assertEquals("约九百步", Wording.paces(850));
        assertEquals("约一千二百步", Wording.paces(1180));
        assertEquals("约两千步", Wording.paces(2000));
        assertEquals("约一千步", Wording.paces(1040));
        assertEquals("不足百步", Wording.paces(40));
    }
}
