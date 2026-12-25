package com.tomato.customer.service;

import com.tomato.auth.Users;
import com.tomato.auth.security.AuthenticatedUserService;
import com.tomato.common.exception.ResourceNotFoundException;
import com.tomato.customer.Customers;
import com.tomato.customer.CustomersRepository;
import com.tomato.customer.dto.CustomerProfileResponse;
import com.tomato.customer.dto.UpdateCustomerRequest;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class CustomerService {

    private final CustomersRepository customersRepository;
    private final AuthenticatedUserService authenticatedUserService;

    public CustomerService(
            CustomersRepository customersRepository,
            AuthenticatedUserService authenticatedUserService) {
        this.customersRepository = customersRepository;
        this.authenticatedUserService = authenticatedUserService;
    }

    @Transactional(readOnly = true)
    public CustomerProfileResponse getMyProfile() {
        Users user = authenticatedUserService.getCurrentUser();
        Customers customer = customersRepository.findByUserId(user.getId())
                .orElseThrow(() -> new ResourceNotFoundException("Customer profile not found"));
        return toResponse(customer, user);
    }

    @Transactional
    public CustomerProfileResponse updateMyProfile(UpdateCustomerRequest request) {
        Users user = authenticatedUserService.getCurrentUser();
        Customers customer = customersRepository.findByUserId(user.getId())
                .orElseThrow(() -> new ResourceNotFoundException("Customer profile not found"));
        String phone = request.phone() == null ? null : request.phone().trim();
        customer.setPhone(phone != null && phone.isEmpty() ? null : phone);
        Customers saved = customersRepository.save(customer);
        return toResponse(saved, user);
    }

    private CustomerProfileResponse toResponse(Customers customer, Users user) {
        return new CustomerProfileResponse(
                customer.getId(),
                user.getId(),
                user.getName(),
                user.getEmail(),
                customer.getPhone());
    }
}
