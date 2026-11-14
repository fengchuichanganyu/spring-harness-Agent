package com.example.springharness.rag;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.web.multipart.MultipartFile;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.AclEntry;
import java.nio.file.attribute.AclEntryPermission;
import java.nio.file.attribute.AclEntryType;
import java.nio.file.attribute.AclFileAttributeView;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.PosixFilePermissions;
import java.nio.file.attribute.UserPrincipal;
import java.util.EnumSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;

/** Keeps uploaded PDFs outside web static resources, addressed only by generated document IDs. */
@Component
public class PaperFileStore {

    private final Path root;

    public PaperFileStore(@Value("${rag.paper-storage-dir:${user.home}/.spring-harness/papers}") String directory) {
        this.root = Paths.get(directory).toAbsolutePath().normalize();
        Path project = Paths.get(System.getProperty("user.dir")).toAbsolutePath().normalize();
        if (root.startsWith(project.resolve("frontend"))
                || root.startsWith(project.resolve("src/main/resources/static"))
                || root.startsWith(project.resolve("target/classes/static"))) {
            throw new IllegalArgumentException("PDF 存储目录不能位于 Web 静态资源目录内");
        }
    }

    public Path store(String docId, MultipartFile upload) throws IOException {
        Path destination = pathFor(docId);
        Files.createDirectories(root);
        if (Files.isSymbolicLink(root)) {
            throw new IOException("PDF 存储目录不能是符号链接");
        }
        restrictAccess(root, true);
        boolean created = false;
        try {
            try (var output = Files.newOutputStream(destination, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)) {
                created = true;
                try (var input = upload.getInputStream()) {
                    input.transferTo(output);
                }
            }
        } catch (IOException e) {
            if (created) Files.deleteIfExists(destination);
            throw e;
        }
        try {
            restrictAccess(destination, false);
        } catch (IOException e) {
            Files.deleteIfExists(destination);
            throw e;
        }
        return destination;
    }

    public Optional<Path> find(String docId) {
        Path path = pathFor(docId);
        return Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS) ? Optional.of(path) : Optional.empty();
    }

    public void delete(String docId) throws IOException {
        Files.deleteIfExists(pathFor(docId));
    }

    private Path pathFor(String docId) {
        if (docId == null || !docId.matches("[0-9a-f]{8}")) {
            throw new IllegalArgumentException("无效的论文 ID");
        }
        Path path = root.resolve(docId + ".pdf").normalize();
        if (!path.getParent().equals(root)) {
            throw new IllegalArgumentException("PDF 路径超出存储目录");
        }
        return path;
    }

    private static void restrictAccess(Path path, boolean directory) throws IOException {
        var posix = Files.getFileAttributeView(path, java.nio.file.attribute.PosixFileAttributeView.class,
                LinkOption.NOFOLLOW_LINKS);
        if (posix != null) {
            Set<PosixFilePermission> permissions = PosixFilePermissions.fromString(directory ? "rwx------" : "rw-------");
            Files.setPosixFilePermissions(path, permissions);
            return;
        }
        AclFileAttributeView acl = Files.getFileAttributeView(path, AclFileAttributeView.class,
                LinkOption.NOFOLLOW_LINKS);
        if (acl == null) {
            throw new IOException("文件系统不支持设置 PDF 私有访问权限");
        }
        UserPrincipal owner = Files.getOwner(path, LinkOption.NOFOLLOW_LINKS);
        AclEntry ownerAccess = AclEntry.newBuilder()
                .setType(AclEntryType.ALLOW)
                .setPrincipal(owner)
                .setPermissions(EnumSet.allOf(AclEntryPermission.class))
                .build();
        acl.setAcl(List.of(ownerAccess));
    }
}
