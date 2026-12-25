package com.tomato.eval;

import com.tomato.auth.Users;
import com.tomato.auth.UsersRepository;
import com.tomato.auth.security.JwtService;
import com.tomato.customer.Customers;
import com.tomato.customer.CustomersRepository;
import com.tomato.eval.dto.EvalActorsRequest;
import com.tomato.eval.dto.EvalActorsResponse;
import com.tomato.location.RiderLocationService;
import com.tomato.restaurant.Restaurants;
import com.tomato.restaurant.RestaurantsRepository;
import com.tomato.rider.Riders;
import com.tomato.rider.RidersRepository;

import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;

@Service
public class EvalService {

    private final UsersRepository usersRepository;
    private final RidersRepository ridersRepository;
    private final RestaurantsRepository restaurantsRepository;
    private final CustomersRepository customersRepository;
    private final PasswordEncoder passwordEncoder;
    private final JwtService jwtService;
    private final RiderLocationService riderLocationService;

    public EvalService(
            UsersRepository usersRepository,
            RidersRepository ridersRepository,
            RestaurantsRepository restaurantsRepository,
            CustomersRepository customersRepository,
            PasswordEncoder passwordEncoder,
            JwtService jwtService,
            RiderLocationService riderLocationService) {
        this.usersRepository = usersRepository;
        this.ridersRepository = ridersRepository;
        this.restaurantsRepository = restaurantsRepository;
        this.customersRepository = customersRepository;
        this.passwordEncoder = passwordEncoder;
        this.jwtService = jwtService;
        this.riderLocationService = riderLocationService;
    }

    @Transactional
    public EvalActorsResponse createActors(EvalActorsRequest request, boolean isolate) {
        String batch = isolate ? "sim" + UUID.randomUUID().toString().replace("-", "")
                : UUID.randomUUID().toString().substring(0, 8);
        int capacity = request.riderCapacity() != null ? request.riderCapacity() : 2;
        double baseLat = request.near().lat();
        double baseLng = request.near().lng();
        String sharedHash = passwordEncoder.encode("EvalPass-" + batch);

        List<EvalActorsResponse.EvalRider> riderDtos = new ArrayList<>(request.riders());
        for (int i = 1; i <= request.riders(); i++) {
            String email = "eval-rider-" + batch + "-" + i + "@tomato.local";
            Users user = createUser("Eval Rider " + i, email, sharedHash, "RIDER");

            Riders rider = new Riders();
            rider.setUser(user);
            rider.setCapacity(capacity);
            Riders saved = ridersRepository.save(rider);

            double lat = jitter(baseLat, 0.01);
            double lng = jitter(baseLng, 0.01);
            try {
                riderLocationService.updateLocation(saved.getId(), lat, lng, email);
            } catch (Exception ignored) {
                // Keep actor creation successful even if location pings come later.
            }

            String token = jwtService.generateToken(user.getEmail(), user.getRole());
            riderDtos.add(new EvalActorsResponse.EvalRider(saved.getId(), token, saved.getCapacity()));
        }

        List<EvalActorsResponse.EvalRestaurant> restaurantDtos = new ArrayList<>(request.restaurants());
        for (int i = 1; i <= request.restaurants(); i++) {
            String email = "eval-restaurant-" + batch + "-" + i + "@tomato.local";
            Users user = createUser("Eval Restaurant " + i, email, sharedHash, "RESTAURANT");

            Restaurants restaurant = new Restaurants();
            restaurant.setUser(user);
            restaurant.setName("Eval Kitchen " + batch + "-" + i);
            restaurant.setLatitude(jitter(baseLat, 0.008));
            restaurant.setLongitude(jitter(baseLng, 0.008));
            Restaurants saved = restaurantsRepository.save(restaurant);

            String token = jwtService.generateToken(user.getEmail(), user.getRole());
            restaurantDtos.add(new EvalActorsResponse.EvalRestaurant(saved.getId(), token));
        }

        List<EvalActorsResponse.EvalCustomer> customerDtos = new ArrayList<>(request.customers());
        for (int i = 1; i <= request.customers(); i++) {
            String email = "eval-customer-" + batch + "-" + i + "@tomato.local";
            Users user = createUser("Eval Customer " + i, email, sharedHash, "CUSTOMER");

            Customers customer = new Customers();
            customer.setUser(user);
            Customers saved = customersRepository.save(customer);

            String token = jwtService.generateToken(user.getEmail(), user.getRole());
            customerDtos.add(new EvalActorsResponse.EvalCustomer(saved.getId(), token));
        }

        return new EvalActorsResponse(riderDtos, restaurantDtos, customerDtos);
    }

    private Users createUser(String name, String email, String passwordHash, String role) {
        Users user = new Users();
        user.setName(name);
        user.setEmail(email);
        user.setPasswordHash(passwordHash);
        user.setRole(role);
        return usersRepository.save(user);
    }

    private double jitter(double base, double range) {
        return base + ThreadLocalRandom.current().nextDouble(-range, range);
    }
}
