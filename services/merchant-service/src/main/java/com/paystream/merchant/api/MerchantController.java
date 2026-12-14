package com.paystream.merchant.api;

import com.paystream.common.id.IdPrefix;
import com.paystream.common.id.PublicIds;
import com.paystream.merchant.api.Dtos.AddUserRequest;
import com.paystream.merchant.api.Dtos.ListResponse;
import com.paystream.merchant.api.Dtos.MerchantResponse;
import com.paystream.merchant.api.Dtos.RegisterRequest;
import com.paystream.merchant.api.Dtos.RegisterResponse;
import com.paystream.merchant.api.Dtos.UpdateUserRequest;
import com.paystream.merchant.api.Dtos.UserResponse;
import com.paystream.merchant.application.MerchantQueryService;
import com.paystream.merchant.application.RegistrationService;
import com.paystream.merchant.application.UserService;
import com.paystream.merchant.domain.MerchantUser;
import com.paystream.merchant.domain.Role;
import com.paystream.merchant.security.Caller;
import jakarta.validation.Valid;
import java.net.URI;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** Merchant registration, profile and team. Controllers only translate HTTP to use cases. */
@RestController
@RequestMapping("/v1/merchants")
public class MerchantController {

    private final RegistrationService registration;
    private final MerchantQueryService queries;
    private final UserService userService;

    public MerchantController(
            RegistrationService registration,
            MerchantQueryService queries,
            UserService userService) {
        this.registration = registration;
        this.queries = queries;
        this.userService = userService;
    }

    @PostMapping
    public ResponseEntity<RegisterResponse> register(@Valid @RequestBody RegisterRequest request) {
        RegistrationService.Registered result =
                registration.register(
                        new RegistrationService.Command(
                                request.displayName(),
                                request.legalName(),
                                request.country(),
                                request.defaultCurrency(),
                                request.owner().email(),
                                request.owner().password()));
        return ResponseEntity.created(URI.create("/v1/merchants/me"))
                .body(
                        new RegisterResponse(
                                MerchantResponse.of(result.merchant()),
                                UserResponse.of(result.owner())));
    }

    @GetMapping("/me")
    public MerchantResponse me(@AuthenticationPrincipal Caller caller) {
        return MerchantResponse.of(queries.me(caller));
    }

    @GetMapping("/me/users")
    public ListResponse<UserResponse> users(@AuthenticationPrincipal Caller caller) {
        return new ListResponse<>(userService.list(caller).stream().map(UserResponse::of).toList());
    }

    @PostMapping("/me/users")
    public ResponseEntity<UserResponse> addUser(
            @AuthenticationPrincipal Caller caller, @Valid @RequestBody AddUserRequest request) {
        MerchantUser user =
                userService.add(
                        caller,
                        new UserService.AddCommand(
                                request.email(), request.password(), Role.valueOf(request.role())));
        return ResponseEntity.created(URI.create("/v1/merchants/me/users/" + user.publicId()))
                .body(UserResponse.of(user));
    }

    @PatchMapping("/me/users/{userId}")
    public UserResponse updateUser(
            @AuthenticationPrincipal Caller caller,
            @PathVariable String userId,
            @Valid @RequestBody UpdateUserRequest request) {
        return UserResponse.of(
                userService.update(
                        caller,
                        PublicIds.decode(IdPrefix.MERCHANT_USER, userId),
                        request.role() == null ? null : Role.valueOf(request.role()),
                        request.status() == null
                                ? null
                                : MerchantUser.Status.valueOf(request.status())));
    }
}
