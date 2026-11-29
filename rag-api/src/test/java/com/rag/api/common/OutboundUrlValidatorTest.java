package com.rag.api.common;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;

class OutboundUrlValidatorTest {

    @Test
    void rejectsPrivateMetadataCgnatUlaAndUnresolvableForPublicUrl() {
        assertThrows(IllegalArgumentException.class,
                () -> OutboundUrlValidator.validatePublicUrl("http://127.0.0.1/secret", "图片下载地址"));
        assertThrows(IllegalArgumentException.class,
                () -> OutboundUrlValidator.validatePublicUrl("http://localhost:8080/api", "图片下载地址"));
        assertThrows(IllegalArgumentException.class,
                () -> OutboundUrlValidator.validatePublicUrl("http://169.254.169.254/latest/meta-data/", "图片下载地址"));
        assertThrows(IllegalArgumentException.class,
                () -> OutboundUrlValidator.validatePublicUrl("http://100.64.0.1/internal", "图片下载地址"));
        assertThrows(IllegalArgumentException.class,
                () -> OutboundUrlValidator.validatePublicUrl("http://[fc00::1]/internal", "图片下载地址"));
        assertThrows(IllegalArgumentException.class,
                () -> OutboundUrlValidator.validatePublicUrl("http://[::ffff:127.0.0.1]/secret", "图片下载地址"));
        assertThrows(IllegalArgumentException.class,
                () -> OutboundUrlValidator.validatePublicUrl("http://127.0.0.1:11434/api/tags", "图片下载地址"));
        assertThrows(IllegalArgumentException.class,
                () -> OutboundUrlValidator.validatePublicUrl("http://nonexistent.invalid.local.test/a.png", "图片下载地址"));
        assertThrows(IllegalArgumentException.class,
                () -> OutboundUrlValidator.validatePublicUrl("file:///etc/passwd", "图片下载地址"));
    }

    @Test
    void modelBaseUrlAllowsLocalOllamaPortOnlyAndRejectsInternalPorts() {
        assertDoesNotThrow(() -> OutboundUrlValidator.validateModelBaseUrl("http://127.0.0.1:11434", true));
        assertThrows(IllegalArgumentException.class,
                () -> OutboundUrlValidator.validateModelBaseUrl("http://127.0.0.1:9200", true));
        assertThrows(IllegalArgumentException.class,
                () -> OutboundUrlValidator.validateModelBaseUrl("http://169.254.169.254:80", true));
        assertThrows(IllegalArgumentException.class,
                () -> OutboundUrlValidator.validateModelBaseUrl("http://100.64.1.2:8000", true));
        assertThrows(IllegalArgumentException.class,
                () -> OutboundUrlValidator.validateModelBaseUrl("http://nonexistent.invalid.local.test:11434", true));
    }

    @Test
    void allowsPublicIpv4Address() {
        assertDoesNotThrow(() -> OutboundUrlValidator.validatePublicUrl("https://8.8.8.8/image.png", "图片下载地址"));
        assertDoesNotThrow(() -> OutboundUrlValidator.validateModelBaseUrl("https://1.1.1.1/v1", true));
    }
}
