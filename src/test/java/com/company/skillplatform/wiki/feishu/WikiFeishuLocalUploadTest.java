package com.company.skillplatform.wiki.feishu;

import com.company.skillplatform.agent.infrastructure.FeishuDocumentMcpProxy;
import com.company.skillplatform.common.application.BusinessException;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class WikiFeishuLocalUploadTest {
    private final FeishuDriveGateway drive = mock(FeishuDriveGateway.class);
    private final FeishuDocumentMcpProxy proxy = mock(FeishuDocumentMcpProxy.class);
    private final FeishuMarkdownDocxWriter writer = new FeishuMarkdownDocxWriter(new ObjectMapper(), drive, proxy);
    private final WikiFeishuTransferService service = new WikiFeishuTransferService(
            null, null, drive, null, null, proxy, writer, null, null, null, null, null, null);

    @Test void writesSupportedMarkdownAsNativeDocx() {
        when(drive.createDocx(5, "folder", "设计")).thenReturn("doc");
        doAnswer(invocation -> {
            java.util.List<com.fasterxml.jackson.databind.JsonNode> blocks = invocation.getArgument(3);
            assertEquals(3, blocks.get(0).path("block_type").asInt());
            return null;
        }).when(drive).createChildren(eq(5L), eq("doc"), eq("doc"), anyList());
        var result = service.uploadLocalFile(5, "folder", "设计.MD", "# 标题".getBytes(StandardCharsets.UTF_8));
        assertEquals("DOCX", result.type());
        verify(drive).createChildren(eq(5L), eq("doc"), eq("doc"),
                anyList());
        verify(drive, never()).uploadFile(anyLong(), any(), anyString(), any(), anyString());
    }

    @Test void keepsUnsupportedMarkdownBytesAsAttachment() {
        byte[] source = "![图](image.png)".getBytes(StandardCharsets.UTF_8);
        when(drive.uploadFile(5, null, "设计.md", source, "application/octet-stream"))
                .thenReturn(new FeishuDriveGateway.Uploaded("file", "https://feishu.cn/file/file"));
        var result = service.uploadLocalFile(5, null, "设计.md", source);
        assertEquals("FILE", result.type());
        assertNotNull(result.fallbackReason());
        verify(drive, never()).createDocx(anyLong(), any(), anyString());
    }

    @Test void reportsPartialDocxInsteadOfCreatingAnotherFile() {
        when(drive.createDocx(5, null, "设计")).thenReturn("doc");
        doThrow(new IllegalStateException()).when(proxy).replaceNativeDocx(5L, "doc", "");
        var error = assertThrows(BusinessException.class,
                () -> service.uploadLocalFile(5, null, "设计.md", "# 标题".getBytes(StandardCharsets.UTF_8)));
        assertEquals("FEISHU_DOCX_WRITE_INCOMPLETE", error.getCode());
        assertTrue(error.getMessage().contains("/docx/doc"));
        verify(drive, never()).uploadFile(anyLong(), any(), anyString(), any(), anyString());
    }
}
