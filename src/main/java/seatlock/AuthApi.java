package seatlock;

import jakarta.servlet.http.*;
import jakarta.validation.Valid;
import jakarta.validation.constraints.*;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.*;
import java.security.Principal;
import java.util.Map;

@RestController
@RequestMapping("/api/auth")
record AuthApi(Accounts accounts, SecurityConfig config) {
    record Registration(@NotBlank @Size(max=80) String name,
                        @Email @NotBlank @Size(max=254) String email,
                        @NotBlank @Size(min=10,max=72) String password) {}

    @PostMapping("/register")
    Accounts.User register(@Valid @RequestBody Registration body,HttpServletResponse res) {
        var credentials = new Accounts.Credentials(body.email(),body.password());
        return accounts.login(accounts.password(credentials,body.name()),res);
    }

    @PostMapping("/login")
    Accounts.User login(@Valid @RequestBody Accounts.Credentials body,HttpServletResponse res) {
        return accounts.login(accounts.password(body,null),res);
    }

    @GetMapping("/me")
    Accounts.User me(Principal principal) { return accounts.user(Long.parseLong(principal.getName())); }

    @GetMapping("/config")
    Map<String,Boolean> configStatus() { return Map.of("google",config.googleEnabled()); }

    @PostMapping("/refresh")
    Accounts.User refresh(HttpServletRequest req,HttpServletResponse res) {
        return accounts.rotate(req,res,false);
    }

    @PostMapping("/logout")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void logout(HttpServletRequest req,HttpServletResponse res) { accounts.rotate(req,res,true); }
}
