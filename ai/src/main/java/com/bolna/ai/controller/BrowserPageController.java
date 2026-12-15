package com.bolna.ai.controller;

import java.util.ArrayList;
import java.util.List;

import com.bolna.ai.dto.BrowserSession;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.client.registration.ClientRegistration;
import org.springframework.security.oauth2.client.registration.ClientRegistrationRepository;
import org.springframework.security.oauth2.core.oidc.user.OidcUser;
import org.springframework.security.web.csrf.CsrfToken;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.GetMapping;

@Controller
class BrowserPageController {
    private final List<ClientRegistration> providers;

    BrowserPageController(ObjectProvider<ClientRegistrationRepository> clients) {
        var available = new ArrayList<ClientRegistration>();
        if (clients.getIfAvailable() instanceof Iterable<?> registrations) {
            for (Object entry : registrations) {
                if (entry instanceof ClientRegistration client && client.getScopes().contains("openid")) {
                    available.add(client);
                }
            }
        }
        providers = List.copyOf(available);
    }

    @GetMapping("/")
    String home() {
        return "redirect:/call";
    }

    @GetMapping("/login")
    String login(@AuthenticationPrincipal OidcUser user, Model model) {
        if (user != null) {
            return "redirect:/call";
        }
        model.addAttribute("screen", "login");
        model.addAttribute("providers", providers);
        return "browser";
    }

    @GetMapping("/call")
    String call(@AuthenticationPrincipal OidcUser user, CsrfToken csrf, Model model) {
        model.addAttribute("screen", "call");
        model.addAttribute("displayName", displayName(user));
        model.addAttribute("csrfToken", csrf.getToken());
        model.addAttribute("csrfHeader", csrf.getHeaderName());
        model.addAttribute("csrfParameter", csrf.getParameterName());
        return "browser";
    }

    @GetMapping("/session")
    ResponseEntity<BrowserSession> session(@AuthenticationPrincipal OidcUser user) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .body(new BrowserSession(user.getIssuer().toString(), user.getSubject(), displayName(user)));
    }

    private static String displayName(OidcUser user) {
        String name = user.getFullName();
        return name == null ? "" : name;
    }
}
