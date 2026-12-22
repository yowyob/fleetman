package com.yowyob.fleet.infrastructure.adapters.inbound.rest.dto;

import jakarta.validation.constraints.NotBlank;

public record LoginRequest(
    @NotBlank(message = "L'identifiant (nom d'utilisateur ou téléphone) est obligatoire") 
    String identifier,
    
    @NotBlank(message = "Le mot de passe est obligatoire") 
    String password
) {}