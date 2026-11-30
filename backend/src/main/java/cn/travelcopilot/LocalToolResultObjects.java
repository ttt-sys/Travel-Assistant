package cn.travelcopilot;

import java.io.IOException;
import java.nio.file.*;
import java.util.Arrays;

/** 本地私有对象目录；临时文件原子发布，拒绝符号链接和目录穿越，不暴露静态下载路径。 */
final class LocalToolResultObjects implements ToolResultObjects {
    private final Path root;

    LocalToolResultObjects(Path root) {
        this.root = root.toAbsolutePath().normalize();
    }

    @Override
    public void put(String key, byte[] content) {
        if (content.length > MAX_BYTES)
            throw new BusinessException(422, "TOOL_RESULT_TOO_LARGE", "工具结果超过2MiB限制");
        Path temporary = null;
        try {
            Path target = path(key);
            Files.createDirectories(target.getParent());
            path(key);
            if (Files.exists(target)) {
                if (!Arrays.equals(read(key), content)) throw corrupt();
                return;
            }
            temporary = Files.createTempFile(target.getParent(), ".upload-", ".tmp");
            Files.write(temporary, content);
            try {
                Files.move(temporary, target, StandardCopyOption.ATOMIC_MOVE);
            } catch (AtomicMoveNotSupportedException unsupported) {
                Files.move(temporary, target);
            } catch (FileAlreadyExistsException concurrent) {
                if (!Arrays.equals(read(key), content)) throw corrupt();
            }
        } catch (IOException failure) {
            throw unavailable(failure);
        } finally {
            if (temporary != null) {
                try {
                    Files.deleteIfExists(temporary);
                } catch (IOException cleanupFailure) {
                    // 数据已发布时不能伪称业务失败；遗留.tmp文件不参与任何读取。
                    org.slf4j.LoggerFactory.getLogger(getClass())
                            .warn("Tool result temporary file cleanup failed");
                }
            }
        }
    }

    @Override
    public byte[] read(String key) {
        try (var input = Files.newInputStream(path(key), LinkOption.NOFOLLOW_LINKS)) {
            byte[] content = input.readNBytes(MAX_BYTES + 1);
            if (content.length > MAX_BYTES) throw corrupt();
            return content;
        } catch (IOException failure) {
            throw unavailable(failure);
        }
    }

    private Path path(String key) throws IOException {
        if (!key.matches("[a-f0-9]{64}/[a-f0-9]{64}\\.json")) throw corrupt();
        Path target = root.resolve(key).normalize();
        if (!target.startsWith(root)) throw corrupt();
        // 检查现有祖先，避免预置junction/symlink将对象读写引到根目录之外。
        for (Path current = target; current != null; current = current.getParent()) {
            if (Files.isSymbolicLink(current)
                    || (Files.exists(current, LinkOption.NOFOLLOW_LINKS)
                            && !current.toRealPath()
                                    .equals(current.toRealPath(LinkOption.NOFOLLOW_LINKS))))
                throw corrupt();
        }
        return target;
    }

    private BusinessException corrupt() {
        return new BusinessException(409, "TOOL_RESULT_CORRUPT", "工具结果内容或引用损坏，请恢复存储后重试");
    }

    private BusinessException unavailable(IOException failure) {
        return new BusinessException(503, "TOOL_RESULT_STORAGE", "工具结果存储不可用，请恢复存储后重试", failure);
    }
}
