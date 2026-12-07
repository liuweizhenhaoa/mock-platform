package com.example.demo;

public class UserService {

    public User getUser(String id) {
        return new User(id, "real-user-" + id, 30);
    }

    public String describe(String id) {
        return "description of " + getUser(id).getName();
    }
}
