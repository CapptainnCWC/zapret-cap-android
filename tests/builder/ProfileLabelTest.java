package org.zapretcap.app;

public final class ProfileLabelTest {
    public static void main(String[] args) {
        verify(true, "Ростелеком — домашний Wi-Fi");
        verify(true, "МТС LTE");
        verify(false, "");
        verify(false, "..");
        verify(false, "../test");
        verify(false, "название\\другой файл");
        verify(false, "провайдер\nстрока");
        verify(false, "a".repeat(61));
        System.out.println("ProfileLabelTest passed");
    }

    private static void verify(boolean expected, String label) {
        if (Data.validProfileLabel(label) != expected) {
            throw new AssertionError("Unexpected validation result for " + label);
        }
    }
}
