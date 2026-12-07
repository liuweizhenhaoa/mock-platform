package com.example.mockplatform.controller;

import com.example.mockplatform.dto.ChangePasswordRequest;
import com.example.mockplatform.dto.LoginRequest;
import com.example.mockplatform.security.AuthMode;
import com.example.mockplatform.service.AccountService;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpSession;
import jakarta.validation.Valid;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.authentication.AuthenticationManager;
import org.springframework.security.authentication.AnonymousAuthenticationToken;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.AuthenticationException;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.web.context.SecurityContextRepository;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

@RestController
@RequestMapping("/api/auth")
public class AuthController {

    private final AuthenticationManager authenticationManager;
    private final SecurityContextRepository securityContextRepository;
    private final AccountService accountService;
    private final AuthMode authMode;

    public AuthController(AuthenticationManager authenticationManager,
                          SecurityContextRepository securityContextRepository,
                          AccountService accountService,
                          AuthMode authMode) {
        this.authenticationManager = authenticationManager;
        this.securityContextRepository = securityContextRepository;
        this.accountService = accountService;
        this.authMode = authMode;
    }

    @PostMapping("/login")
    public ResponseEntity<Map<String, Object>> login(@Valid @RequestBody LoginRequest request,
                                                     HttpServletRequest httpRequest,
                                                     HttpServletResponse httpResponse) {
        if (authMode.isLocalMode()) {
            return ResponseEntity.badRequest().body(Map.of(
                    "status", 400,
                    "code", "AUTH_DISABLED",
                    "message", "本机免登录模式已启用；如需登录请配置账号或绑定非 loopback 地址"));
        }
        Authentication authentication;
        try {
            authentication = authenticationManager.authenticate(
                    new UsernamePasswordAuthenticationToken(request.username(), request.password()));
        } catch (AuthenticationException e) {
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("status", 401);
            body.put("message", "Invalid username or password");
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED).body(body);
        }

        SecurityContext context = SecurityContextHolder.createEmptyContext();
        context.setAuthentication(authentication);
        SecurityContextHolder.setContext(context);
        securityContextRepository.saveContext(context, httpRequest, httpResponse);
        httpRequest.getSession(true);

        return ResponseEntity.ok(userInfo(authentication));
    }

    @GetMapping("/me")
    public Map<String, Object> me(Authentication authentication) {
        if (authMode.isLocalMode()) {
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("username", AuthMode.LOCAL_USERNAME);
            body.put("displayName", AuthMode.LOCAL_DISPLAY_NAME);
            body.put("roles", List.of("ROLE_ADMIN"));
            body.put("authenticated", true);
            body.put("mustChangePassword", false);
            body.put("authEnabled", false);
            body.put("mode", "local");
            return body;
        }
        if (authentication == null || !authentication.isAuthenticated()
                || authentication instanceof AnonymousAuthenticationToken) {
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("authenticated", false);
            body.put("authEnabled", true);
            body.put("mode", "authenticated");
            return body;
        }
        return userInfo(authentication);
    }

    @PostMapping("/logout")
    public Map<String, Object> logout(HttpServletRequest request) {
        if (authMode.isLocalMode()) {
            return Map.of("loggedOut", true, "mode", "local");
        }
        HttpSession session = request.getSession(false);
        if (session != null) {
            session.invalidate();
        }
        SecurityContextHolder.clearContext();
        return Map.of("loggedOut", true, "mode", "authenticated");
    }

    @PostMapping("/change-password")
    public Map<String, Object> changePassword(@Valid @RequestBody ChangePasswordRequest request,
                                              Authentication authentication) {
        if (authMode.isLocalMode()) {
            throw new IllegalArgumentException("本机免登录模式未启用账号密码，请配置账号后再修改密码");
        }
        if (authentication == null || !authentication.isAuthenticated()
                || authentication instanceof AnonymousAuthenticationToken) {
            throw new IllegalStateException("Authentication required");
        }
        accountService.changePassword(authentication.getName(),
                request.oldPassword(), request.newPassword());
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("changed", true);
        body.put("mustChangePassword", false);
        return body;
    }

    private Map<String, Object> userInfo(Authentication authentication) {
        List<String> roles = authentication.getAuthorities().stream()
                .map(GrantedAuthority::getAuthority)
                .toList();
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("username", authentication.getName());
        body.put("displayName", authentication.getName());
        body.put("roles", roles);
        body.put("authenticated", true);
        body.put("mustChangePassword", accountService.mustChangePassword(authentication.getName()));
        body.put("authEnabled", true);
        body.put("mode", "authenticated");
        return body;
    }
}
