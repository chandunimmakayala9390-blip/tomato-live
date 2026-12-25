package com.tomato.rider.service;

import com.tomato.auth.Users;
import com.tomato.auth.security.AuthenticatedUserService;
import com.tomato.common.exception.ResourceNotFoundException;
import com.tomato.rider.Riders;
import com.tomato.rider.RidersRepository;
import com.tomato.rider.dto.RiderResponse;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class RiderService {

    private final RidersRepository ridersRepository;
    private final AuthenticatedUserService authenticatedUserService;

    public RiderService(
            RidersRepository ridersRepository,
            AuthenticatedUserService authenticatedUserService) {
        this.ridersRepository = ridersRepository;
        this.authenticatedUserService = authenticatedUserService;
    }

    @Transactional(readOnly = true)
    public RiderResponse getMyProfile() {
        Users user = authenticatedUserService.getCurrentUser();
        Riders rider = ridersRepository.findByUserId(user.getId())
                .orElseThrow(() -> new ResourceNotFoundException("Rider profile not found"));
        return new RiderResponse(rider.getId(), user.getId(), user.getName(), user.getEmail(), rider.getCapacity());
    }
}
