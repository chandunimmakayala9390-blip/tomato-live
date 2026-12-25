package com.tomato.auth.service;

import com.tomato.auth.Users;
import com.tomato.auth.UsersRepository;
import com.tomato.auth.dto.AuthResponse;
import com.tomato.auth.dto.LoginRequest;
import com.tomato.auth.dto.RegisterRequest;
import com.tomato.auth.security.JwtService;
import com.tomato.common.exception.BusinessException;
import com.tomato.customer.Customers;
import com.tomato.customer.CustomersRepository;

import org.springframework.http.HttpStatus;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class AuthService {

    private final UsersRepository usersRepository;
    private final CustomersRepository customersRepository;
    private final PasswordEncoder passwordEncoder;
    private final JwtService jwtService;

    public AuthService(
            UsersRepository usersRepository,
            CustomersRepository customersRepository,
            PasswordEncoder passwordEncoder,
            JwtService jwtService) {
        this.usersRepository = usersRepository;
        this.customersRepository = customersRepository;
        this.passwordEncoder = passwordEncoder;
        this.jwtService = jwtService;
    }

    @Transactional
    public AuthResponse register(RegisterRequest request) {
        String email = request.email().trim().toLowerCase();

        if (usersRepository.existsByEmail(email)) {
            throw new BusinessException(HttpStatus.CONFLICT, "Email is already registered");
        }

        Users user = new Users();
        user.setName(request.name().trim());
        user.setEmail(email);
        user.setPasswordHash(passwordEncoder.encode(request.password()));
        user.setRole("CUSTOMER");

        Users savedUser = usersRepository.save(user);

        Customers customer = new Customers();
        customer.setUser(savedUser);
        customersRepository.save(customer);

        String token = jwtService.generateToken(savedUser.getEmail(), savedUser.getRole());

        return new AuthResponse(
                token,
                "Bearer",
                savedUser.getId(),
                savedUser.getName(),
                savedUser.getEmail(),
                savedUser.getRole());
    }

    public AuthResponse login(LoginRequest request) {
        String email = request.email().trim().toLowerCase();

        Users user = usersRepository.findByEmail(email)
                .orElseThrow(() -> new BusinessException(
                        HttpStatus.UNAUTHORIZED, "Invalid email or password"));

        if (!passwordEncoder.matches(request.password(), user.getPasswordHash())) {
            throw new BusinessException(HttpStatus.UNAUTHORIZED, "Invalid email or password");
        }

        String token = jwtService.generateToken(user.getEmail(), user.getRole());

        return new AuthResponse(
                token,
                "Bearer",
                user.getId(),
                user.getName(),
                user.getEmail(),
                user.getRole());
    }
}
