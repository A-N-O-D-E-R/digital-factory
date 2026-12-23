package com.anode.factory.forge;

import com.anode.factory.repository.CodeRepository;
import com.anode.factory.repository.ForgeType;
import com.anode.factory.repository.Repositories;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

/** What the configured forges offer, for an admin to register without typing paths. */
@RestController
class AvailableRepositoriesController {

    private static final Logger log = LoggerFactory.getLogger(AvailableRepositoriesController.class);

    /** {@code error}: why a forge could not be listed (the others are). */
    record Available(ForgeType forge, String path, boolean registered, String error) {}

    private final List<Forge> forges;
    private final Repositories repositories;

    AvailableRepositoriesController(List<Forge> forges, Repositories repositories) {
        this.forges = forges;
        this.repositories = repositories;
    }

    @GetMapping("/api/repositories/available")
    @PreAuthorize("hasRole('ADMIN')")
    List<Available> available() {
        Set<String> registered = repositories.all().stream().map(CodeRepository::key).collect(Collectors.toSet());
        List<Available> all = new ArrayList<>();
        for (Forge forge : forges) {
            try {
                forge.available().forEach(path -> all.add(new Available(forge.type(), path,
                        registered.contains(CodeRepository.key(forge.type(), path)), null)));
            } catch (RuntimeException e) {
                log.warn("Cannot list the repositories of {}", forge.type(), e);
                all.add(new Available(forge.type(), null, false, e.getMessage()));
            }
        }
        return all;
    }
}
