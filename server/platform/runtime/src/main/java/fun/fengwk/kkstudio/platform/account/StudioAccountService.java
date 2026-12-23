package fun.fengwk.kkstudio.platform.account;

import org.jspecify.annotations.Nullable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.util.StringUtils;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.common.notification.NotificationBus;
import fun.fengwk.kkstudio.platform.account.dto.StudioAccountDTO;
import fun.fengwk.kkstudio.platform.account.dto.StudioRole;
import fun.fengwk.kkstudio.platform.account.dto.StudioUserDTO;
import fun.fengwk.kkstudio.platform.events.PlatformAccessRevokedEvent;
import fun.fengwk.kkstudio.platform.events.PlatformAccountEnabledEvent;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

@Service
public class StudioAccountService {
  public record Login(String token, StudioAccountDTO user) {}

  public record UserSummary(UUID userId, String username, boolean enabled) {}

  private static final Pattern USERNAME = Pattern.compile("^[a-z0-9][a-z0-9._-]{0,31}$");
  private final StudioAccountRepository repository;
  private final @Nullable NotificationBus notifications;
  private final @Nullable ApplicationEventPublisher events;
  private final PasswordHasher passwords = new PasswordHasher();
  private final SecureRandom random = new SecureRandom();
  private final String dummyPasswordHash = passwords.encode("dummy-password");

  @Autowired
  public StudioAccountService(
      StudioAccountRepository repository,
      NotificationBus notifications,
      ApplicationEventPublisher events) {
    this.repository = repository;
    this.notifications = notifications;
    this.events = events;
  }

  /** Constructor for isolated account tests which intentionally omit event delivery. */
  public StudioAccountService(
      StudioAccountRepository repository, @Nullable NotificationBus notifications) {
    this(repository, notifications, null);
  }

  /** Constructor for isolated account tests which intentionally omit notifications and events. */
  public StudioAccountService(StudioAccountRepository repository) {
    this(repository, null, null);
  }

  @Transactional
  public Login login(@Nullable String username, @Nullable String password) {
    if (!StringUtils.hasText(username) || !StringUtils.hasText(password)) {
      throw invalidCredentials();
    }
    var candidate = repository.byUsername(username).orElse(null);
    boolean valid =
        passwords.matches(
            password, candidate == null ? dummyPasswordHash : candidate.passwordHash());
    if (!valid || candidate == null) {
      throw invalidCredentials();
    }
    var user =
        repository.lockById(candidate.id()).orElseThrow(StudioAccountService::invalidCredentials);
    if (!user.enabled()
        || !user.username().equals(username)
        || !user.passwordHash().equals(candidate.passwordHash())) {
      throw invalidCredentials();
    }
    repository.deleteExpired(user.id());
    byte[] token = new byte[32];
    random.nextBytes(token);
    String encodedToken = Base64.getUrlEncoder().withoutPadding().encodeToString(token);
    repository.session(hash(encodedToken.getBytes(StandardCharsets.UTF_8)), user.id());
    return new Login(encodedToken, new StudioAccountDTO(user.id(), user.username(), user.role()));
  }

  public static StudioSessionDigest sessionDigest(String token) {
    Objects.requireNonNull(token, "token");
    return new StudioSessionDigest(
        HexFormat.of().formatHex(hash(token.getBytes(StandardCharsets.UTF_8))));
  }

  /** Stable non-secret owner identifier derived from the login token digest. */
  public static UUID loginSessionId(String token) {
    return sessionDigest(token).loginSessionId();
  }

  @Transactional(readOnly = true)
  public Set<UUID> activeLoginSessionIds(UUID userId) {
    return repository.activeSessionTokenHashes(userId).stream()
        .map(StudioSessionDigest::loginSessionId)
        .collect(Collectors.toUnmodifiableSet());
  }

  public record GrantEligibility(boolean enabled, Set<UUID> activeLoginSessionIds) {}

  /** Missing accounts are omitted; sessions are read only for accounts with browser grants. */
  @Transactional(readOnly = true)
  public Map<UUID, GrantEligibility> grantEligibility(List<UUID> users, Set<UUID> browserUsers) {
    Map<UUID, GrantEligibility> result = new HashMap<>();
    for (var row : repository.grantEligibility(users, browserUsers)) {
      var account =
          result.computeIfAbsent(
              row.userId(), ignored -> new GrantEligibility(row.enabled(), new HashSet<>()));
      if (row.tokenHash() != null) {
        account.activeLoginSessionIds().add(StudioSessionDigest.loginSessionId(row.tokenHash()));
      }
    }
    result.replaceAll(
        (user, account) ->
            new GrantEligibility(account.enabled(), Set.copyOf(account.activeLoginSessionIds())));
    return Map.copyOf(result);
  }

  @Transactional(readOnly = true)
  public Optional<StudioPrincipal> authenticate(String token) {
    if (token == null) {
      return Optional.empty();
    }
    return authenticateByDigest(sessionDigest(token));
  }

  @Transactional(readOnly = true)
  public Optional<StudioPrincipal> authenticateByDigest(StudioSessionDigest digest) {
    if (digest == null) {
      return Optional.empty();
    }
    return repository
        .sessionPrincipal(HexFormat.of().parseHex(digest.value()))
        .map(u -> new StudioPrincipal(u.id(), u.username(), u.role()));
  }

  @Transactional(readOnly = true)
  public StudioAccountDTO me(StudioPrincipal principal) {
    var user =
        repository.byId(principal.userId()).orElseThrow(() -> DomainException.notFound("user"));
    return new StudioAccountDTO(user.id(), user.username(), user.role());
  }

  @Transactional
  public void logout(String token) {
    repository.deleteSession(hash(token.getBytes(StandardCharsets.UTF_8)));
    if (notifications != null) {
      notifications.publish("studio_account_logout", loginSessionId(token).toString());
    }
  }

  @Transactional
  public void changePassword(
      StudioPrincipal principal, String token, String currentPassword, String newPassword) {
    validatePassword(newPassword);
    var user =
        repository.lockById(principal.userId()).orElseThrow(() -> DomainException.notFound("user"));
    byte[] tokenHash = hash(token.getBytes(StandardCharsets.UTF_8));
    if (repository
        .sessionPrincipal(tokenHash)
        .filter(session -> user.id().equals(session.id()))
        .isEmpty()) {
      throw DomainException.unauthorized("NOT_AUTHENTICATED", "Login required");
    }
    if (!passwords.matches(currentPassword, user.passwordHash())) {
      throw DomainException.validationReason("WRONG_PASSWORD", "Current password is incorrect");
    }
    repository.save(
        user.id(), user.username(), passwords.encode(newPassword), user.role(), user.enabled());
    publishSessionRevocations(repository.deleteSessionsExcept(user.id(), tokenHash));
  }

  @Transactional(readOnly = true)
  public List<StudioUserDTO> list() {
    return repository.list().stream().map(this::view).toList();
  }

  @Transactional(readOnly = true)
  public List<UserSummary> summaries(List<UUID> ids) {
    return repository.summaries(ids).stream()
        .map(user -> new UserSummary(user.userId(), user.username(), user.enabled()))
        .toList();
  }

  /** Initializes a fresh installation without changing any existing accounts. */
  @Transactional(isolation = Isolation.READ_COMMITTED)
  public void bootstrapAdmin(@Nullable String username, @Nullable String password) {
    repository.lockAdminMutations();
    if (repository.countEnabledAdmins() > 0) {
      return;
    }
    if (repository.hasUsers()) {
      throw new IllegalStateException("Studio has accounts but no enabled administrator");
    }
    String adminUsername = username == null ? "kkstudio" : username;
    if (!isValidUsername(adminUsername)) {
      throw new IllegalStateException("KK_STUDIO_BOOTSTRAP_ADMIN_USERNAME is not a valid username");
    }
    if (password == null) {
      throw new IllegalStateException(
          "Set KK_STUDIO_BOOTSTRAP_ADMIN_PASSWORD to initialize the first Studio administrator");
    }
    if (!isValidPassword(password) || "kkstudio".equals(password)) {
      throw new IllegalStateException(
          "KK_STUDIO_BOOTSTRAP_ADMIN_PASSWORD must contain 8 to 128 characters, cannot be blank,"
              + " and cannot be the disposable test password");
    }
    repository.create(
        UUID.randomUUID(), adminUsername, passwords.encode(password), StudioRole.ADMIN);
  }

  @Transactional
  public StudioUserDTO create(
      @Nullable String username, @Nullable String password, @Nullable StudioRole role) {
    validateUsername(username);
    validatePassword(password);
    if (role == null) {
      throw DomainException.validationReason("INVALID_ARGUMENT", "Role is required");
    }
    repository.lockAdminMutations();
    try {
      repository.create(UUID.randomUUID(), username, passwords.encode(password), role);
    } catch (DuplicateKeyException ex) {
      throw DomainException.conflict("USERNAME_EXISTS", "Username already exists");
    }
    return view(repository.byUsername(username).orElseThrow());
  }

  @Transactional
  public StudioUserDTO update(
      UUID id,
      @Nullable String username,
      @Nullable StudioRole role,
      @Nullable String password,
      @Nullable Boolean enabled) {
    if (username == null && role == null && password == null && enabled == null) {
      throw DomainException.validationReason(
          "INVALID_ARGUMENT", "At least one user change is required");
    }
    if (username != null) {
      validateUsername(username);
    }
    if (password != null) {
      validatePassword(password);
    }
    repository.lockAdminMutations();
    var old = repository.lockById(id).orElseThrow(() -> DomainException.notFound("user"));
    boolean removesAdmin =
        old.enabled()
            && old.role() == StudioRole.ADMIN
            && (role == StudioRole.USER || Boolean.FALSE.equals(enabled));
    if (removesAdmin && repository.countEnabledAdmins() <= 1) {
      throw DomainException.conflict(
          "LAST_ADMIN", "At least one enabled administrator is required");
    }
    String hash = password == null ? null : passwords.encode(password);
    boolean disabling = old.enabled() && Boolean.FALSE.equals(enabled);
    boolean enabling = !old.enabled() && Boolean.TRUE.equals(enabled);
    try {
      repository.save(
          id,
          username == null ? old.username() : username,
          hash,
          role == null ? old.role() : role,
          enabled == null ? old.enabled() : enabled);
    } catch (DuplicateKeyException ex) {
      throw DomainException.conflict("USERNAME_EXISTS", "Username already exists");
    }
    if (hash != null || Boolean.FALSE.equals(enabled)) {
      List<byte[]> deletedSessions = repository.deleteSessions(id);
      if (hash != null) {
        publishSessionRevocations(deletedSessions);
      }
    }
    if (notifications != null) {
      if (disabling) {
        notifications.publish("studio_account_disabled", id.toString());
      } else if (enabling) {
        notifications.publish("studio_account_enabled", id.toString());
      }
    }
    if (events != null) {
      if (disabling) {
        events.publishEvent(new PlatformAccessRevokedEvent.UserDisabled(id));
      } else if (enabling) {
        events.publishEvent(new PlatformAccountEnabledEvent(id));
      }
    }
    return view(repository.byId(id).orElseThrow());
  }

  private void publishSessionRevocations(List<byte[]> sessionHashes) {
    if (notifications == null) {
      return;
    }
    notifications.publishAll(
        "studio_account_logout",
        sessionHashes.stream()
            .map(StudioSessionDigest::loginSessionId)
            .map(UUID::toString)
            .toList());
  }

  private StudioUserDTO view(StudioAccountRepository.User u) {
    return new StudioUserDTO(u.id(), u.username(), u.role(), u.enabled(), u.createdAt());
  }

  private static DomainException invalidCredentials() {
    return DomainException.unauthorized("INVALID_CREDENTIALS", "Invalid username or password");
  }

  private static void validateUsername(@Nullable String value) {
    if (!isValidUsername(value)) {
      throw DomainException.validationReason("INVALID_ARGUMENT", "Invalid username");
    }
  }

  private static boolean isValidUsername(@Nullable String value) {
    return value != null && USERNAME.matcher(value).matches();
  }

  private static void validatePassword(@Nullable String value) {
    if (!isValidPassword(value)) {
      throw DomainException.validationReason(
          "INVALID_ARGUMENT", "Password must contain 8 to 128 characters and cannot be blank");
    }
  }

  private static boolean isValidPassword(@Nullable String value) {
    return value != null && !value.isBlank() && value.length() >= 8 && value.length() <= 128;
  }

  private static byte[] hash(byte[] token) {
    try {
      return MessageDigest.getInstance("SHA-256").digest(token);
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException(e);
    }
  }
}
