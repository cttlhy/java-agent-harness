package com.javaagentharness.tools;

import com.javaagentharness.context.ToolException;
import com.javaagentharness.schema.ToolErrorCode;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.Paths;

/**
 * 工作区路径沙箱：将模型给出的路径解析到 workDir 内，越界则拒绝。
 */
public final class WorkspacePaths {

    private WorkspacePaths() {
    }

    /**
     * 将 {@code rawPath} 解析为位于 {@code workDir} 内的绝对路径。
     * <p>
     * 流程：resolve → normalize → toRealPath（尽量跟随符号链接）→ startsWith(workDirReal)。
     * 目标尚不存在时，沿父目录向上找到已存在的祖先再校验，避免通过软链逃逸。
     *
     * @throws ToolException {@link ToolErrorCode#PATH_ESCAPE} 当解析结果越出工作区
     */
    public static Path resolveInside(String workDir, String rawPath) {
        if (workDir == null || workDir.isBlank()) {
            throw new IllegalArgumentException("workDir 不能为空");
        }
        if (rawPath == null || rawPath.isBlank()) {
            throw new ToolException(ToolErrorCode.PATH_ESCAPE, "路径不能为空");
        }

        Path root = Paths.get(workDir).toAbsolutePath().normalize();
        Path rootReal = toRealPathPreferNoFollow(root);

        Path candidate = root.resolve(rawPath).normalize().toAbsolutePath();
        Path checkPath = resolveForBoundaryCheck(candidate);

        if (!checkPath.startsWith(rootReal)) {
            throw new ToolException(
                    ToolErrorCode.PATH_ESCAPE,
                    "路径越出工作区边界，请使用工作区相对路径: " + rawPath);
        }
        return candidate;
    }

    /**
     * 对已存在路径尽量解析到真实路径；不存在则沿父目录向上解析后再拼回相对尾部。
     */
    private static Path resolveForBoundaryCheck(Path candidate) {
        if (Files.exists(candidate, LinkOption.NOFOLLOW_LINKS) || Files.exists(candidate)) {
            return toRealPathPreferNoFollow(candidate);
        }

        Path parent = candidate.getParent();
        while (parent != null && !Files.exists(parent)) {
            parent = parent.getParent();
        }
        if (parent == null) {
            return candidate;
        }

        Path parentReal = toRealPathPreferNoFollow(parent);
        Path relative = parent.relativize(candidate);
        return parentReal.resolve(relative).normalize();
    }

    /**
     * 优先 toRealPath；失败则退回绝对归一化路径（NOFOLLOW 兜底语义）。
     */
    private static Path toRealPathPreferNoFollow(Path path) {
        try {
            return path.toRealPath();
        } catch (IOException ignored) {
            try {
                return path.toRealPath(LinkOption.NOFOLLOW_LINKS);
            } catch (IOException ignoredAgain) {
                return path.toAbsolutePath().normalize();
            }
        }
    }
}
