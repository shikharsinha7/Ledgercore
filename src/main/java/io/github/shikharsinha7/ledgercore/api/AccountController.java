package io.github.shikharsinha7.ledgercore.api;

import static io.github.shikharsinha7.ledgercore.domain.ErrorCode.ACCOUNT_NOT_FOUND;
import static io.github.shikharsinha7.ledgercore.domain.ErrorCode.EXTERNAL_REF_TAKEN;

import io.github.shikharsinha7.ledgercore.posting.AccountRepository;
import io.github.shikharsinha7.ledgercore.posting.AccountRepository.Account;
import java.net.URI;
import java.util.Optional;
import java.util.UUID;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

/**
 * Create and read customer accounts. Enough to try transfers by hand; there is no update, freeze or close endpoint
 * (docs/design.md, section 2).
 *
 * <p>Creating an account moves no money, so it doesn't take an {@code Idempotency-Key}. A client that may retry a
 * create sends an {@code external_ref}: a retry then gets {@code 409 EXTERNAL_REF_TAKEN} naming the account that
 * already exists, instead of a duplicate.
 */
@RestController
public class AccountController {

    private final AccountRepository accounts;

    public AccountController(AccountRepository accounts) {
        this.accounts = accounts;
    }

    @PostMapping(path = "/v1/accounts", consumes = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<AccountView> create(@RequestAttribute(TenantInterceptor.TENANT) UUID tenantId,
                                              @RequestBody(required = false) String body) {
        CreateAccountRequest request = CreateAccountRequest.parse(body);

        Optional<Account> created = accounts.create(tenantId, request.externalRef(), request.currency());
        if (created.isEmpty()) {
            long existing = accounts.findIdByExternalRef(tenantId, request.externalRef()).orElseThrow();
            throw new ApiException(EXTERNAL_REF_TAKEN,
                    "external_ref \"" + request.externalRef() + "\" is already used by account " + existing);
        }
        Account account = created.get();
        return ResponseEntity.created(URI.create("/v1/accounts/" + account.id())).body(AccountView.of(account));
    }

    @GetMapping("/v1/accounts/{id}")
    public AccountView get(@RequestAttribute(TenantInterceptor.TENANT) UUID tenantId, @PathVariable long id) {
        return accounts.find(tenantId, id)
                .map(AccountView::of)
                .orElseThrow(() -> new ApiException(ACCOUNT_NOT_FOUND, "account " + id + " was not found"));
    }
}
