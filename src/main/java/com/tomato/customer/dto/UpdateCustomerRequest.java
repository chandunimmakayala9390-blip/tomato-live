package com.tomato.customer.dto;

import jakarta.validation.constraints.Size;

public record UpdateCustomerRequest(
        @Size(max = 20, message = "Phone cannot exceed 20 characters")
        String phone) {
}
