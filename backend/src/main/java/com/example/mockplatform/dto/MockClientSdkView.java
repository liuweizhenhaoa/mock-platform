package com.example.mockplatform.dto;

import java.util.List;

/**
 * 平台声明的最新前端 SDK 版本与升级/脚手架指引。由 {@code GET /api/mock-client/sdk} 公开返回
 * （不需要只读 token），供 npx 脚手架与前端接入页判断「本地 SDK 是否需要升级」。
 *
 * <p>只声明 latestVersion / minimumVersion，不读取业务项目依赖：版本比较由 SDK CLI 的
 * {@code src/sdk-version.js} 或前端接入页完成，避免服务端猜测本地装了什么。</p>
 */
public record MockClientSdkView(
        String packageName,
        String latestVersion,
        String minimumVersion,
        String cliCommand,
        String installCommand,
        String upgradeCommand,
        List<String> generatedFiles,
        List<Feature> features) {

    public record Feature(String version, String title, String detail) {
    }

    public MockClientSdkView {
        generatedFiles = generatedFiles == null ? List.of() : List.copyOf(generatedFiles);
        features = features == null ? List.of() : List.copyOf(features);
    }
}
