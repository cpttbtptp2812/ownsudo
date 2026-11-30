package com.ownsudo.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.ownsudo.entity.GitRepositoryEntity;
import com.ownsudo.repository.GitRepositoryEntityRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.io.*;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.*;
import java.util.concurrent.TimeUnit;

@Service
public class GitService {

    private static final Logger log = LoggerFactory.getLogger(GitService.class);
    private static final String CACHE_BASE_DIR = "./data/git_cache";

    @Autowired
    private GitRepositoryEntityRepository repository;

    @Autowired
    private GitSecretEncryptionService gitSecretEncryptionService;

    @Value("${ownagent.git.allowed-hosts:github.com,gitlab.com,gitee.com,bitbucket.org}")
    private String allowedGitHosts;

    @Value("${ownagent.git.known-hosts-file:}")
    private String configuredKnownHostsFile;

    @Value("${ownagent.git.allow-system-ssh-key:false}")
    private boolean allowSystemSshKey;

    private final ObjectMapper objectMapper = new ObjectMapper();

    public static class GitProbeResult {
        public boolean ok;
        public String status; // CONNECTED, ERROR
        public String branch;
        public String commitSha;
        public String commitAuthor;
        public String commitMessage;
        public String commitTime;
        public Integer filesCount;
        public String healthStatus; // HEALTHY, WARNING, ERROR
        public String healthMessage;
        public String error;

        public GitProbeResult() {}
    }

    public static class BranchesResult {
        public boolean ok;
        public String defaultBranch;
        public List<String> branches = new ArrayList<>();
        public String error;

        public BranchesResult() {}
    }

    public static class RemoteRepoItem {
        public String name;
        public String fullName;
        public String description;
        public String cloneUrl;
        public String sshUrl;
        public String defaultBranch;
        public boolean isPrivate;
        public String updatedAt;

        public RemoteRepoItem() {}
    }

    public static class RemoteRepoListResult {
        public boolean ok;
        public List<RemoteRepoItem> repositories = new ArrayList<>();
        public String error;
        public int statusCode;
    }

    public List<GitRepositoryEntity> getAll(String workflowId) {
        if (workflowId != null && !workflowId.isBlank()) {
            return repository.findByWorkflowIdOrGlobalOrderByCreatedAtDesc(workflowId);
        }
        return repository.findAllByOrderByCreatedAtDesc();
    }

    public Optional<GitRepositoryEntity> getById(String id) {
        return repository.findById(id);
    }

    private void validateRepoUrl(String rawUrl, String authType) {
        String value = rawUrl == null ? "" : rawUrl.trim();
        boolean sshUrl = false;
        String host;
        String path;

        if (value.startsWith("git@")) {
            java.util.regex.Matcher matcher = java.util.regex.Pattern
                    .compile("^git@([^:]+):(.+)$").matcher(value);
            if (!matcher.matches()) throw new IllegalArgumentException("Invalid SSH repository URL");
            host = matcher.group(1).toLowerCase(Locale.ROOT);
            path = matcher.group(2);
            sshUrl = true;
        } else {
            URI uri;
            try {
                uri = URI.create(value);
            } catch (IllegalArgumentException invalid) {
                throw new IllegalArgumentException("Invalid repository URL");
            }
            host = uri.getHost() == null ? "" : uri.getHost().toLowerCase(Locale.ROOT);
            path = uri.getPath() == null ? "" : uri.getPath();
            if ("ssh".equalsIgnoreCase(uri.getScheme())) {
                sshUrl = true;
                if (uri.getUserInfo() != null && !"git".equalsIgnoreCase(uri.getUserInfo())) {
                    throw new SecurityException("SSH repository URLs may only use the git user");
                }
                if (uri.getPort() != -1 && uri.getPort() != 22) {
                    throw new SecurityException("Non-standard SSH ports are not allowed");
                }
            } else if ("https".equalsIgnoreCase(uri.getScheme())) {
                if (uri.getUserInfo() != null || uri.getQuery() != null || uri.getFragment() != null) {
                    throw new SecurityException("HTTPS repository URLs cannot contain embedded credentials, query or fragment");
                }
                if (uri.getPort() != -1 && uri.getPort() != 443) {
                    throw new SecurityException("Non-standard HTTPS ports are not allowed");
                }
            } else {
                throw new SecurityException("Only HTTPS and SSH repository URLs are supported");
            }
        }

        if (host.isBlank() || path.isBlank() || path.contains("..") || path.contains("\\")
                || path.contains("?") || path.contains("#")) {
            throw new SecurityException("Invalid repository host or path");
        }
        if (sshUrl != "ssh".equalsIgnoreCase(authType)) {
            throw new SecurityException("SSH URLs require SSH authentication; HTTPS URLs require token or no authentication");
        }

        Set<String> allowed = new HashSet<>(Set.of("github.com", "gitlab.com", "gitee.com", "bitbucket.org"));
        if (allowedGitHosts != null) {
            Arrays.stream(allowedGitHosts.split(","))
                    .map(String::trim)
                    .filter(valuePart -> !valuePart.isEmpty())
                    .map(valuePart -> valuePart.toLowerCase(Locale.ROOT))
                    .forEach(allowed::add);
        }
        if (!allowed.contains(host)) {
            throw new SecurityException("Git host is not allowlisted; configure OWNAGENT_GIT_ALLOWED_HOSTS for custom hosts");
        }
    }

    private File configureSsh(String sshKey, Map<String, String> env) throws IOException {
        File tempKeyFile = null;
        try {
            String keyPath;
            if (sshKey == null || sshKey.isBlank() || "SYSTEM".equalsIgnoreCase(sshKey.trim())) {
                if (!allowSystemSshKey) {
                    throw new SecurityException("Server default SSH identity is disabled; provide a dedicated private key");
                }
                keyPath = Paths.get(System.getProperty("user.home"), ".ssh", "id_ed25519").toAbsolutePath().toString();
                if (!Files.isRegularFile(Paths.get(keyPath))) {
                    throw new SecurityException("Configured server SSH identity file does not exist");
                }
            } else {
                tempKeyFile = File.createTempFile("ownagent-git-ssh-", ".key");
                Files.writeString(tempKeyFile.toPath(), sshKey.trim(), StandardCharsets.UTF_8);
                try {
                    Files.setPosixFilePermissions(tempKeyFile.toPath(), PosixFilePermissions.fromString("rw-------"));
                } catch (UnsupportedOperationException ignored) {
                    tempKeyFile.setReadable(false, false);
                    tempKeyFile.setReadable(true, true);
                    tempKeyFile.setWritable(false, false);
                    tempKeyFile.setWritable(true, true);
                }
                keyPath = tempKeyFile.getAbsolutePath();
            }

            Path knownHosts = configuredKnownHostsFile == null || configuredKnownHostsFile.isBlank()
                    ? Paths.get(System.getProperty("user.home"), ".ssh", "known_hosts")
                    : Paths.get(configuredKnownHostsFile.trim());
            if (!Files.isRegularFile(knownHosts)) {
                throw new SecurityException("SSH known_hosts file is required; configure OWNAGENT_GIT_KNOWN_HOSTS_FILE");
            }

            String command = "ssh -i \"" + keyPath.replace("\\", "/")
                    + "\" -o IdentitiesOnly=yes -o BatchMode=yes -o StrictHostKeyChecking=yes"
                    + " -o UserKnownHostsFile=\"" + knownHosts.toAbsolutePath().toString().replace("\\", "/")
                    + "\" -o ForwardAgent=no -o ClearAllForwardings=yes";
            env.put("GIT_SSH_COMMAND", command);
            return tempKeyFile;
        } catch (IOException | RuntimeException error) {
            if (tempKeyFile != null) tempKeyFile.delete();
            throw error;
        }
    }

    private void configureTokenAuth(String accessToken, Map<String, String> env) {
        if (accessToken == null || accessToken.isBlank()) return;
        env.put("GIT_CONFIG_COUNT", "1");
        env.put("GIT_CONFIG_KEY_0", "http.extraheader");
        env.put("GIT_CONFIG_VALUE_0", "AUTHORIZATION: bearer " + accessToken.trim());
    }

    public static String normalizeRepoUrl(String url) {
        if (url == null) return "";
        String clean = url.trim().toLowerCase();
        clean = clean.replaceAll("/+$", "");
        clean = clean.replaceAll("\\.git$", "");
        clean = clean.replaceAll("^git@([^:]+):", "$1/");
        clean = clean.replaceAll("^https?://", "");
        return clean;
    }

    public GitRepositoryEntity save(GitRepositoryEntity entity) {
        if (entity.getRepoUrl() == null || entity.getRepoUrl().isBlank()) {
            throw new IllegalArgumentException("Repository URL is required");
        }
        String authType = entity.getAuthType() == null || entity.getAuthType().isBlank()
                ? "none" : entity.getAuthType().trim().toLowerCase(Locale.ROOT);
        if (!Set.of("none", "token", "ssh").contains(authType)) {
            throw new IllegalArgumentException("Unsupported Git authentication type");
        }
        validateRepoUrl(entity.getRepoUrl(), authType);

        GitRepositoryEntity existing = null;
        if (entity.getId() != null && !entity.getId().isBlank()) {
            existing = repository.findById(entity.getId()).orElse(null);
        }
        if (existing == null) {
            String normalized = normalizeRepoUrl(entity.getRepoUrl());
            existing = repository.findAll().stream()
                    .filter(item -> item.getId() != null && normalized.equals(normalizeRepoUrl(item.getRepoUrl())))
                    .findFirst().orElse(null);
        }
        if (existing != null) {
            entity.setId(existing.getId());
            if (entity.getCreatedAt() == null) entity.setCreatedAt(existing.getCreatedAt());
        } else if (entity.getId() == null || entity.getId().isBlank()) {
            entity.setId("repo-" + UUID.randomUUID().toString().substring(0, 8));
        }

        String tokenInput = entity.getAccessToken();
        String sshInput = entity.getSshKey();
        if (existing != null && "token".equals(authType) && (tokenInput == null || tokenInput.isBlank())) {
            tokenInput = existing.getAccessToken();
        }
        if (existing != null && "ssh".equals(authType) && (sshInput == null || sshInput.isBlank())) {
            sshInput = existing.getSshKey();
        }

        String tokenForProbe = "token".equals(authType) ? gitSecretEncryptionService.decryptForUse(tokenInput) : "";
        String sshForProbe = "ssh".equals(authType) ? gitSecretEncryptionService.decryptForUse(sshInput) : "";
        if ("ssh".equals(authType) && "SYSTEM".equalsIgnoreCase(sshForProbe) && !allowSystemSshKey) {
            throw new SecurityException("Server default SSH identity is disabled; provide a dedicated private key");
        }

        entity.setAuthType(authType);
        if (entity.getBranch() == null || entity.getBranch().isBlank()) entity.setBranch("main");
        String probeBranch = entity.getBranch().contains(",")
                ? entity.getBranch().split(",")[0].trim()
                : entity.getBranch();

        GitProbeResult probe = testRemoteConnection(
                entity.getRepoUrl(), probeBranch, authType, tokenForProbe, sshForProbe
        );

        if (probe.ok) {
            entity.setStatus("connected");
            entity.setLastCommitSha(probe.commitSha);
            entity.setLastCommitAuthor(probe.commitAuthor);
            entity.setLastCommitMessage(probe.commitMessage);
            entity.setLastCommitTime(probe.commitTime);
            entity.setFilesCount(probe.filesCount);
            entity.setHealthStatus(probe.healthStatus);
            entity.setHealthMessage(probe.healthMessage);
            entity.setErrorMsg(null);
        } else {
            entity.setStatus("error");
            entity.setHealthStatus("error");
            entity.setHealthMessage("仓库连接检测未通过");
            entity.setErrorMsg(probe.error);
        }

        entity.setAccessToken("token".equals(authType) ? gitSecretEncryptionService.encrypt(tokenForProbe) : null);
        entity.setSshKey("ssh".equals(authType) ? gitSecretEncryptionService.encrypt(sshForProbe) : null);
        if (entity.getCreatedAt() == null) entity.setCreatedAt(LocalDateTime.now());
        entity.setUpdatedAt(LocalDateTime.now());
        return repository.save(entity);
    }

    public GitRepositoryEntity sync(String id) {
        GitRepositoryEntity entity = repository.findById(id)
                .orElseThrow(() -> new IllegalArgumentException("\u672a\u627e\u5230\u4ee3\u7801\u5e93: " + id));

        String probeBranch = entity.getBranch().contains(",")
                ? entity.getBranch().split(",")[0].trim()
                : entity.getBranch();

        GitProbeResult probe = testRemoteConnection(
                entity.getRepoUrl(),
                probeBranch,
                entity.getAuthType(),
                gitSecretEncryptionService.decryptForUse(entity.getAccessToken()),
                gitSecretEncryptionService.decryptForUse(entity.getSshKey())
        );

        if (probe.ok) {
            entity.setStatus("connected");
            entity.setLastCommitSha(probe.commitSha);
            entity.setLastCommitAuthor(probe.commitAuthor);
            entity.setLastCommitMessage(probe.commitMessage);
            entity.setLastCommitTime(probe.commitTime);
            entity.setFilesCount(probe.filesCount);
            entity.setHealthStatus(probe.healthStatus);
            entity.setHealthMessage(probe.healthMessage);
            entity.setErrorMsg(null);
        } else {
            entity.setStatus("error");
            entity.setHealthStatus("error");
            entity.setErrorMsg(probe.error);
            entity.setHealthMessage("\u540c\u6b65\u5931\u8d25: " + probe.error);
        }
        entity.setUpdatedAt(LocalDateTime.now());
        return repository.save(entity);
    }

    public BranchesResult listRemoteBranches(String repoUrl, String authType, String accessToken, String sshKey) {
        BranchesResult result = new BranchesResult();
        File tempKeyFile = null;
        try {
            validateRepoUrl(repoUrl, authType);
            Map<String, String> env = new HashMap<>();
            if ("ssh".equalsIgnoreCase(authType)) {
                tempKeyFile = configureSsh(sshKey, env);
            } else if ("token".equalsIgnoreCase(authType)) {
                configureTokenAuth(accessToken, env);
            }

            ProcessResult headResult = runProcess(
                    List.of("git", "ls-remote", "--symref", repoUrl, "HEAD"), env, null, 15
            );
            if (headResult.exitCode != 0) {
                result.error = "Unable to read remote HEAD: " + safeProcessError(headResult);
                return result;
            }
            for (String line : headResult.stdout.split("\\r?\\n")) {
                if (line.startsWith("ref: refs/heads/") && line.endsWith("\tHEAD")) {
                    result.defaultBranch = line.substring("ref: refs/heads/".length(), line.length() - "\tHEAD".length());
                    break;
                }
            }

            ProcessResult branchesResult = runProcess(
                    List.of("git", "ls-remote", "--heads", repoUrl), env, null, 15
            );
            if (branchesResult.exitCode != 0) {
                result.error = "Unable to read remote branches: " + safeProcessError(branchesResult);
                return result;
            }

            Set<String> branches = new LinkedHashSet<>();
            for (String line : branchesResult.stdout.split("\\r?\\n")) {
                String[] parts = line.split("\\t", 2);
                if (parts.length == 2 && parts[1].startsWith("refs/heads/")) {
                    branches.add(parts[1].substring("refs/heads/".length()));
                }
            }
            if (branches.isEmpty()) {
                result.error = "Remote repository returned no branch references";
                return result;
            }
            result.branches.addAll(branches);
            if (result.defaultBranch == null || !branches.contains(result.defaultBranch)) {
                result.defaultBranch = result.branches.get(0);
            }
            result.ok = true;
            return result;
        } catch (Exception error) {
            result.ok = false;
            result.error = error.getMessage() == null ? error.getClass().getSimpleName() : error.getMessage();
            return result;
        } finally {
            if (tempKeyFile != null && tempKeyFile.exists()) tempKeyFile.delete();
        }
    }

    public GitProbeResult testRemoteConnection(
            String repoUrl, String branch, String authType, String accessToken, String sshKey
    ) {
        GitProbeResult result = new GitProbeResult();
        File tempKeyFile = null;
        try {
            validateRepoUrl(repoUrl, authType);
            String targetBranch = branch == null || branch.isBlank() ? "main" : branch.trim();
            Map<String, String> env = new HashMap<>();
            if ("ssh".equalsIgnoreCase(authType)) {
                tempKeyFile = configureSsh(sshKey, env);
            } else if ("token".equalsIgnoreCase(authType)) {
                configureTokenAuth(accessToken, env);
            }

            ProcessResult remoteResult = runProcess(
                    List.of("git", "ls-remote", "--heads", repoUrl, "refs/heads/" + targetBranch),
                    env, null, 15
            );
            if (remoteResult.exitCode != 0) {
                result.ok = false;
                result.status = "error";
                result.error = "Remote branch lookup failed: " + safeProcessError(remoteResult);
                result.healthStatus = "error";
                result.healthMessage = "Remote branch could not be verified";
                return result;
            }

            String commitSha = null;
            for (String line : remoteResult.stdout.split("\\r?\\n")) {
                String[] parts = line.split("\\t", 2);
                if (parts.length == 2 && parts[1].equals("refs/heads/" + targetBranch)) {
                    commitSha = parts[0].trim();
                    break;
                }
            }
            if (commitSha == null || commitSha.isBlank()) {
                result.ok = false;
                result.status = "error";
                result.error = "Branch not found on remote: " + targetBranch;
                result.healthStatus = "error";
                result.healthMessage = "The requested branch does not exist on the remote repository";
                return result;
            }

            result.ok = true;
            result.status = "connected";
            result.branch = targetBranch;
            result.commitSha = commitSha;
            result.healthStatus = "warning";
            result.healthMessage = "Remote branch is reachable; commit metadata is being read";
            inspectCommitMetadata(repoUrl, targetBranch, env, result);
            return result;
        } catch (Exception error) {
            result.ok = false;
            result.status = "error";
            result.error = error.getMessage() == null ? error.getClass().getSimpleName() : error.getMessage();
            result.healthStatus = "error";
            result.healthMessage = "Repository connection check failed";
            return result;
        } finally {
            if (tempKeyFile != null && tempKeyFile.exists()) tempKeyFile.delete();
        }
    }

    private void inspectCommitMetadata(String repoUrl, String branch, Map<String, String> env, GitProbeResult result) {
        String repoHash = md5(repoUrl + "#" + branch);
        File cacheDir = new File(CACHE_BASE_DIR, repoHash);
        if (!cacheDir.exists()) {
            if (!cacheDir.mkdirs() && !cacheDir.isDirectory()) {
                result.healthStatus = "warning";
                result.healthMessage = "Remote branch is reachable, but local metadata cache could not be created";
                return;
            }
            ProcessResult clone = runProcess(
                    List.of("git", "clone", "--bare", "--depth=1", "--single-branch", "--branch", branch, repoUrl, cacheDir.getAbsolutePath()),
                    env, null, 25
            );
            if (clone.exitCode != 0) {
                log.warn("Git metadata clone failed: {}", clone.stderr);
                result.healthStatus = "warning";
                result.healthMessage = "Remote branch is reachable, but commit metadata could not be cloned";
                return;
            }
        } else {
            ProcessResult fetch = runProcess(
                    List.of("git", "--git-dir=" + cacheDir.getAbsolutePath(), "fetch", "--depth=1", "origin", branch),
                    env, null, 15
            );
            if (fetch.exitCode != 0) {
                result.healthStatus = "warning";
                result.healthMessage = "Remote branch is reachable, but cached commit metadata could not be refreshed";
                return;
            }
        }

        ProcessResult logResult = runProcess(
                List.of("git", "--git-dir=" + cacheDir.getAbsolutePath(), "log", "-1", "--format=%h|%an|%ae|%s|%ci"),
                env, null, 10
        );
        if (logResult.exitCode != 0 || logResult.stdout.isBlank()) {
            result.healthStatus = "warning";
            result.healthMessage = "Remote branch is reachable, but latest commit metadata is unavailable";
            return;
        }

        String[] parts = logResult.stdout.trim().split("\\|", 5);
        if (parts.length < 4) {
            result.healthStatus = "warning";
            result.healthMessage = "Latest commit metadata response was incomplete";
            return;
        }
        result.commitSha = parts[0].trim();
        result.commitAuthor = parts[1].trim() + " <" + parts[2].trim() + ">";
        result.commitMessage = parts[3].trim();
        result.commitTime = parts.length >= 5 && !parts[4].isBlank() ? parts[4].trim() : null;

        ProcessResult filesResult = runProcess(
                List.of("git", "--git-dir=" + cacheDir.getAbsolutePath(), "log", "-1", "--name-only", "--format="),
                env, null, 10
        );
        if (filesResult.exitCode != 0) {
            result.filesCount = null;
            result.healthStatus = "warning";
            result.healthMessage = "Commit metadata was retrieved, but changed-file names could not be read";
            return;
        }

        int fileCount = 0;
        List<String> sensitiveNames = new ArrayList<>();
        for (String fileName : filesResult.stdout.split("\\r?\\n")) {
            String file = fileName.trim();
            if (file.isEmpty()) continue;
            fileCount++;
            String lower = file.toLowerCase(Locale.ROOT);
            if (lower.endsWith(".env") || lower.contains(".env.") || lower.endsWith(".pem")
                    || lower.endsWith(".key") || lower.contains("id_rsa") || lower.contains("id_ed25519")
                    || lower.contains("secret") || lower.contains("credentials")) {
                sensitiveNames.add(file);
            }
        }
        result.filesCount = fileCount;
        if (!sensitiveNames.isEmpty()) {
            result.healthStatus = "warning";
            result.healthMessage = "Sensitive-looking filenames detected; file contents were not scanned: " + String.join(", ", sensitiveNames);
        } else {
            result.healthStatus = "healthy";
            result.healthMessage = "Latest commit metadata and changed-file names were retrieved; filename-only sensitive-name check found no matches";
        }
    }

    private static class ProcessResult {
        final int exitCode;
        final String stdout;
        final String stderr;

        ProcessResult(int exitCode, String stdout, String stderr) {
            this.exitCode = exitCode;
            this.stdout = stdout == null ? "" : stdout;
            this.stderr = stderr == null ? "" : stderr;
        }
    }

    private ProcessResult runProcess(List<String> command, Map<String, String> env, File workingDir, int timeoutSeconds) {
        java.util.concurrent.ExecutorService readers = java.util.concurrent.Executors.newFixedThreadPool(2);
        Process process = null;
        try {
            ProcessBuilder builder = new ProcessBuilder(command);
            if (workingDir != null) builder.directory(workingDir);
            if (env != null) builder.environment().putAll(env);
            process = builder.start();
            Process running = process;
            java.util.concurrent.Future<String> stdoutFuture = readers.submit(() -> readStream(running.getInputStream()));
            java.util.concurrent.Future<String> stderrFuture = readers.submit(() -> readStream(running.getErrorStream()));

            boolean finished = process.waitFor(Math.max(1, Math.min(timeoutSeconds, 120)), java.util.concurrent.TimeUnit.SECONDS);
            if (!finished) {
                process.destroyForcibly();
                process.waitFor(3, java.util.concurrent.TimeUnit.SECONDS);
                return new ProcessResult(124, stdoutFuture.get(5, java.util.concurrent.TimeUnit.SECONDS),
                        "Process timed out after " + timeoutSeconds + " seconds");
            }
            return new ProcessResult(process.exitValue(),
                    stdoutFuture.get(5, java.util.concurrent.TimeUnit.SECONDS),
                    stderrFuture.get(5, java.util.concurrent.TimeUnit.SECONDS));
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            if (process != null) process.destroyForcibly();
            return new ProcessResult(130, "", "Process interrupted");
        } catch (Exception error) {
            if (process != null) process.destroyForcibly();
            return new ProcessResult(1, "", "Process execution failed: " + error.getClass().getSimpleName());
        } finally {
            readers.shutdownNow();
        }
    }

    private String readStream(java.io.InputStream stream) {
        try (stream) {
            return new String(stream.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException error) {
            return "";
        }
    }

    private String safeProcessError(ProcessResult result) {
        String error = result.stderr == null || result.stderr.isBlank() ? result.stdout : result.stderr;
        if (error == null || error.isBlank()) return "Git process exited with code " + result.exitCode;
        return error.length() > 1200 ? error.substring(0, 1200) : error;
    }

    private String md5(String value) {
        try {
            byte[] digest = java.security.MessageDigest.getInstance("MD5")
                    .digest(value.getBytes(StandardCharsets.UTF_8));
            return java.util.HexFormat.of().formatHex(digest);
        } catch (Exception error) {
            throw new IllegalStateException("Unable to derive Git cache key", error);
        }
    }

    public void delete(String id) {
        GitRepositoryEntity entity = repository.findById(id)
                .orElseThrow(() -> new IllegalArgumentException("Repository not found: " + id));
        String branchValue = entity.getBranch() == null ? "main" : entity.getBranch();
        for (String branch : branchValue.split(",")) {
            File cacheDir = resolveCacheDir(entity.getRepoUrl(), branch.trim());
            deleteDirectory(cacheDir);
        }
        repository.delete(entity);
    }

    private void deleteDirectory(File directory) {
        if (directory == null || !directory.exists()) return;
        try (var paths = Files.walk(directory.toPath())) {
            paths.sorted(Comparator.reverseOrder()).forEach(path -> {
                try { Files.deleteIfExists(path); }
                catch (IOException error) { log.warn("Unable to remove Git cache entry: {}", path.getFileName()); }
            });
        } catch (IOException error) {
            log.warn("Unable to remove Git cache directory: {}", directory.getName());
        }
    }

    /**
     * ?? Token ?????????/????????? Git ????
     */
    public RemoteRepoListResult listUserRepositories(String accessToken, String gitHost) {
        RemoteRepoListResult result = new RemoteRepoListResult();
        if (accessToken == null || accessToken.isBlank()) {
            result.ok = false;
            result.error = "Access token is required";
            return result;
        }

        try {
            HttpClient client = HttpClient.newBuilder()
                    .connectTimeout(Duration.ofSeconds(10))
                    .followRedirects(HttpClient.Redirect.NEVER)
                    .build();

            String apiUrl = "https://api.github.com/user/repos?per_page=100&sort=updated";
            if ("gitlab".equalsIgnoreCase(gitHost) || accessToken.startsWith("glpat-")) {
                apiUrl = "https://gitlab.com/api/v4/projects?membership=true&per_page=100&order_by=updated_at";
            } else if ("gitee".equalsIgnoreCase(gitHost)) {
                apiUrl = "https://gitee.com/api/v5/user/repos?sort=updated&per_page=100";
            }

            HttpRequest.Builder reqBuilder = HttpRequest.newBuilder()
                    .uri(URI.create(apiUrl))
                    .timeout(Duration.ofSeconds(15))
                    .header("User-Agent", "OwnAgentPlatform/2.0")
                    .header("Accept", "application/json");

            if (apiUrl.contains("gitlab.com")) {
                reqBuilder.header("PRIVATE-TOKEN", accessToken.trim());
            } else if (apiUrl.contains("gitee.com")) {
                reqBuilder.header("Authorization", "token " + accessToken.trim());
            } else {
                reqBuilder.header("Authorization", "Bearer " + accessToken.trim());
            }

            HttpResponse<String> response = client.send(reqBuilder.build(), HttpResponse.BodyHandlers.ofString());
            result.statusCode = response.statusCode();
            if (response.statusCode() != 200) {
                result.ok = false;
                result.error = "Git provider returned HTTP " + response.statusCode();
                return result;
            }

            JsonNode root = objectMapper.readTree(response.body());
            if (!root.isArray()) {
                result.ok = false;
                result.error = "Git provider returned an unexpected repository list response";
                return result;
            }

            for (JsonNode node : root) {
                RemoteRepoItem item = new RemoteRepoItem();
                item.name = node.path("name").asText();
                item.fullName = node.path("full_name").asText(node.path("path_with_namespace").asText(item.name));
                item.description = node.path("description").asText("");
                item.cloneUrl = node.path("clone_url").asText(node.path("http_url_to_repo").asText(""));
                item.sshUrl = node.path("ssh_url").asText(node.path("ssh_url_to_repo").asText(""));
                item.defaultBranch = node.path("default_branch").asText("");
                item.isPrivate = node.path("private").asBoolean(node.path("visibility").asText("").equals("private"));
                item.updatedAt = node.path("updated_at").asText("");
                result.repositories.add(item);
            }
            result.ok = true;
            return result;
        } catch (Exception error) {
            result.ok = false;
            result.error = "Git provider request failed: " + error.getClass().getSimpleName();
            return result;
        }
    }

    public Map<String, Object> verifyToken(String accessToken, String gitHost) {
        Map<String, Object> result = new HashMap<>();
        if (accessToken == null || accessToken.isBlank()) {
            result.put("ok", false);
            result.put("error", "访问令牌 (Token) 不能为空");
            return result;
        }

        try {
            HttpClient client = HttpClient.newBuilder()
                    .connectTimeout(Duration.ofSeconds(10))
                    .build();

            String apiUrl = "https://api.github.com/user";
            if ("gitlab".equalsIgnoreCase(gitHost) || accessToken.startsWith("glpat-")) {
                apiUrl = "https://gitlab.com/api/v4/user";
            } else if ("gitee".equalsIgnoreCase(gitHost)) {
                apiUrl = "https://gitee.com/api/v5/user";
            }

            HttpRequest.Builder reqBuilder = HttpRequest.newBuilder()
                    .uri(URI.create(apiUrl))
                    .timeout(Duration.ofSeconds(12))
                    .header("User-Agent", "OwnAgentPlatform/2.0")
                    .header("Accept", "application/json");

            if (apiUrl.contains("gitlab.com")) {
                reqBuilder.header("PRIVATE-TOKEN", accessToken.trim());
            } else if (apiUrl.contains("gitee.com")) {
                reqBuilder.header("Authorization", "token " + accessToken.trim());
            } else {
                reqBuilder.header("Authorization", "Bearer " + accessToken.trim());
            }

            HttpResponse<String> resp = client.send(reqBuilder.build(), HttpResponse.BodyHandlers.ofString());
            if (resp.statusCode() == 200) {
                JsonNode userNode = objectMapper.readTree(resp.body());
                result.put("ok", true);
                String login = userNode.path("login").asText(userNode.path("username").asText("user"));
                String name = userNode.path("name").asText(login);
                String avatarUrl = userNode.path("avatar_url").asText(userNode.path("avatar_url").asText(""));
                result.put("login", login);
                result.put("name", name);
                result.put("avatarUrl", avatarUrl);
                result.put("bio", userNode.path("bio").asText(""));
                result.put("publicRepos", userNode.path("public_repos").asInt(0));
                result.put("totalPrivateRepos", userNode.path("total_private_repos").asInt(0));
                return result;
            } else {
                result.put("ok", false);
                result.put("error", "Token 验证失败: HTTP " + resp.statusCode() + " (请检查令牌有效性及 repo 权限)");
                return result;
            }
        } catch (Exception ex) {
            log.error("Token 验证异常: {}", ex.getMessage());
            result.put("ok", false);
            result.put("error", "连接服务超时或网络异常: " + ex.getMessage());
            return result;
        }
    }

    public static class GitCommitItem {
        public String sha;
        public String author;
        public String message;
        public String time;

        public GitCommitItem() {}
        public GitCommitItem(String sha, String author, String message, String time) {
            this.sha = sha;
            this.author = author;
            this.message = message;
            this.time = time;
        }
    }

    public static class GitFileDiffItem {
        public String path;
        public String status;
        public int additions;
        public int deletions;

        public GitFileDiffItem() {}
        public GitFileDiffItem(String path, String status, int additions, int deletions) {
            this.path = path;
            this.status = status;
            this.additions = additions;
            this.deletions = deletions;
        }
    }

    public static class GitDiffResult {
        public boolean ok;
        public String commitSha;
        public String author;
        public String message;
        public String time;
        public List<GitFileDiffItem> files = new ArrayList<>();
        public String diffText;
        public String error;
    }

    private File resolveCacheDir(String effectiveUrl, String branch) {
        String repoHash = md5(effectiveUrl + "#" + branch);
        return new File(CACHE_BASE_DIR, repoHash);
    }

    public List<GitCommitItem> getCommitHistory(String repoId, int limit) {
        List<GitCommitItem> list = new ArrayList<>();
        GitRepositoryEntity entity = repository.findById(repoId).orElse(null);
        if (entity == null) return list;

        String branch = entity.getBranch() != null ? entity.getBranch() : "main";
        if (branch.contains(",")) branch = branch.split(",")[0].trim();
        File cacheDir = resolveCacheDir(entity.getRepoUrl(), branch);
        if (!cacheDir.exists()) {
            try {
                sync(repoId);
                cacheDir = resolveCacheDir(entity.getRepoUrl(), branch);
            } catch (Exception ignored) {}
        }
        if (!cacheDir.exists()) {
            if (entity.getLastCommitSha() != null) {
                list.add(new GitCommitItem(
                    entity.getLastCommitSha(),
                    entity.getLastCommitAuthor(),
                    entity.getLastCommitMessage(),
                    entity.getLastCommitTime()
                ));
            }
            return list;
        }

        int n = limit > 0 ? Math.min(limit, 100) : 15;
        List<String> cmd = List.of(
            "git", "--git-dir=" + cacheDir.getAbsolutePath(),
            "log", "-" + n, "--format=%h|%an <%ae>|%s|%ci"
        );
        ProcessResult res = runProcess(cmd, Collections.emptyMap(), null, 15);
        if (res.exitCode == 0 && !res.stdout.isBlank()) {
            for (String line : res.stdout.split("\\r?\\n")) {
                line = line.trim();
                if (line.isEmpty()) continue;
                String[] parts = line.split("\\|", 4);
                if (parts.length >= 3) {
                    String sha = parts[0].trim();
                    String author = parts[1].trim();
                    String message = parts[2].trim();
                    String time = parts.length >= 4 && !parts[3].isBlank() ? parts[3].trim() : null;
                    list.add(new GitCommitItem(sha, author, message, time));
                }
            }
        }
        if (list.isEmpty() && entity.getLastCommitSha() != null) {
            list.add(new GitCommitItem(
                entity.getLastCommitSha(),
                entity.getLastCommitAuthor(),
                entity.getLastCommitMessage(),
                entity.getLastCommitTime()
            ));
        }
        return list;
    }

    public GitDiffResult getCommitDiff(String repoId, String sha, String filePath) {
        GitDiffResult result = new GitDiffResult();
        GitRepositoryEntity entity = repository.findById(repoId).orElse(null);
        if (entity == null) {
            result.ok = false;
            result.error = "未找到代码库: " + repoId;
            return result;
        }

        String branch = entity.getBranch() != null ? entity.getBranch() : "main";
        if (branch.contains(",")) branch = branch.split(",")[0].trim();
        File cacheDir = resolveCacheDir(entity.getRepoUrl(), branch);
        if (!cacheDir.exists()) {
            try {
                sync(repoId);
                cacheDir = resolveCacheDir(entity.getRepoUrl(), branch);
            } catch (Exception ignored) {}
        }
        if (!cacheDir.exists()) {
            result.ok = false;
            result.error = "代码库本地缓存未就绪";
            return result;
        }

        String targetSha = (sha != null && !sha.isBlank()) ? sha.trim() : (entity.getLastCommitSha() != null ? entity.getLastCommitSha() : "HEAD");
        if (!"HEAD".equals(targetSha) && !targetSha.matches("[0-9a-fA-F]{7,40}")) {
            result.ok = false;
            result.error = "Commit SHA must be a 7-40 character hexadecimal hash";
            return result;
        }

        // 1. 获取提交元信息
        List<String> metaCmd = List.of(
            "git", "--git-dir=" + cacheDir.getAbsolutePath(),
            "log", "-1", "--format=%h|%an <%ae>|%s|%ci", targetSha
        );
        ProcessResult metaRes = runProcess(metaCmd, Collections.emptyMap(), null, 10);
        if (metaRes.exitCode == 0 && !metaRes.stdout.isBlank()) {
            String[] parts = metaRes.stdout.trim().split("\\|", 4);
            if (parts.length >= 3) {
                result.commitSha = parts[0].trim();
                result.author = parts[1].trim();
                result.message = parts[2].trim();
                if (parts.length >= 4) result.time = parts[3].trim();
            }
        } else {
            result.commitSha = targetSha;
            result.author = entity.getLastCommitAuthor();
            result.message = entity.getLastCommitMessage();
            result.time = entity.getLastCommitTime();
        }

        // 2. 获取改动文件列表 (numstat)
        List<String> numstatCmd = List.of(
            "git", "--git-dir=" + cacheDir.getAbsolutePath(),
            "show", "--numstat", "--format=", targetSha
        );
        ProcessResult numstatRes = runProcess(numstatCmd, Collections.emptyMap(), null, 15);
        if (numstatRes.exitCode == 0 && !numstatRes.stdout.isBlank()) {
            for (String line : numstatRes.stdout.split("\\r?\\n")) {
                line = line.trim();
                if (line.isEmpty()) continue;
                String[] cols = line.split("\\t");
                if (cols.length >= 3) {
                    int add = 0;
                    int del = 0;
                    try { add = Integer.parseInt(cols[0].trim()); } catch (Exception ignored) {}
                    try { del = Integer.parseInt(cols[1].trim()); } catch (Exception ignored) {}
                    String p = cols[2].trim();
                    String status = "M";
                    if (add > 0 && del == 0) status = "A";
                    else if (add == 0 && del > 0) status = "D";
                    result.files.add(new GitFileDiffItem(p, status, add, del));
                }
            }
        }

        // 3. 获取 Diff 文本
        List<String> diffCmd = new ArrayList<>();
        diffCmd.add("git");
        diffCmd.add("--git-dir=" + cacheDir.getAbsolutePath());
        diffCmd.add("show");
        diffCmd.add("--format=");
        diffCmd.add(targetSha);
        if (filePath != null && !filePath.isBlank()) {
            diffCmd.add("--");
            diffCmd.add(filePath.trim());
        }

        ProcessResult diffRes = runProcess(diffCmd, Collections.emptyMap(), null, 25);
        if (diffRes.exitCode == 0) {
            String fullDiff = diffRes.stdout;
            if (fullDiff.length() > 250000) {
                fullDiff = fullDiff.substring(0, 250000) + "\n\n... [改动过大，其余 Diff 已自动折叠截断] ...";
            }
            result.diffText = fullDiff;
            result.ok = true;
        } else {
            result.ok = false;
            result.error = diffRes.stderr;
        }

        return result;
    }

    public Map<String, Object> createBranch(String repoId, String baseBranch, String branchName) {
        Map<String, Object> res = new HashMap<>();
        GitRepositoryEntity entity = repository.findById(repoId).orElse(null);
        if (entity == null) {
            res.put("ok", false);
            res.put("error", "未找到代码库: " + repoId);
            return res;
        }

        String branch = entity.getBranch() != null ? entity.getBranch() : "main";
        if (branch.contains(",")) branch = branch.split(",")[0].trim();
        File cacheDir = resolveCacheDir(entity.getRepoUrl(), branch);
        if (!cacheDir.exists()) {
            res.put("ok", false);
            res.put("error", "本地仓库尚未缓存");
            return res;
        }

        String targetBase = (baseBranch != null && !baseBranch.isBlank()) ? baseBranch.trim() : branch;
        if (branchName == null || branchName.isBlank()) {
            res.put("ok", false);
            res.put("error", "Branch name is required");
            return res;
        }
        String cleanBranch = branchName.trim();
        if (!cleanBranch.matches("[A-Za-z0-9][A-Za-z0-9._/-]{0,99}")
                || cleanBranch.contains("..") || cleanBranch.contains("//")
                || cleanBranch.endsWith("/") || cleanBranch.endsWith(".lock")
                || cleanBranch.contains("@{")
                || !targetBase.matches("[A-Za-z0-9][A-Za-z0-9._/-]{0,99}")
                || targetBase.contains("..") || targetBase.contains("//")
                || targetBase.endsWith("/") || targetBase.endsWith(".lock")
                || targetBase.contains("@{")) {
            res.put("ok", false);
            res.put("error", "Invalid Git branch name");
            return res;
        }

        List<String> cmd = List.of(
            "git", "--git-dir=" + cacheDir.getAbsolutePath(),
            "branch", cleanBranch, targetBase
        );
        ProcessResult pRes = runProcess(cmd, Collections.emptyMap(), null, 15);
        if (pRes.exitCode == 0) {
            res.put("ok", true);
            res.put("branch", cleanBranch);
            res.put("baseBranch", targetBase);
            res.put("message", "已在本地 Git 缓存中创建分支 " + cleanBranch + "，尚未推送到远程仓库");
        } else {
            res.put("ok", false);
            res.put("error", pRes.stderr.isBlank() ? pRes.stdout : pRes.stderr);
        }
        return res;
    }

}