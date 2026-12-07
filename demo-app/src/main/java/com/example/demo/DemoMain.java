package com.example.demo;

public final class DemoMain {

    public static void main(String[] args) {
        System.out.println("[demo] starting method mock demo");
        UserService userService = new UserService();

        User mockedUser = userService.getUser("1");
        boolean instanceMocked = "Mocked Alice".equals(mockedUser.getName())
                && mockedUser.getAge() == 18;
        System.out.println("[demo] UserService#getUser(\"1\") -> " + mockedUser
                + "  => " + (instanceMocked ? "MOCKED" : "NOT MOCKED"));

        String greeting = DemoUtils.greeting("agent");
        boolean staticMocked = "Hello from mock platform".equals(greeting);
        System.out.println("[demo] DemoUtils#greeting(\"agent\") -> \"" + greeting + "\""
                + "  => " + (staticMocked ? "MOCKED" : "NOT MOCKED"));

        User realUser = userService.getUser("999");
        boolean passThrough = realUser.getName().equals("real-user-999");
        System.out.println("[demo] UserService#getUser(\"999\") -> " + realUser
                + "  => " + (passThrough ? "REAL" : "UNEXPECTED"));

        int sum = DemoUtils.add(2, 3);
        boolean primitivePassThrough = sum == 5;
        System.out.println("[demo] DemoUtils#add(2, 3) -> " + sum
                + "  => " + (primitivePassThrough ? "REAL" : "UNEXPECTED"));

        if (instanceMocked && staticMocked && passThrough && primitivePassThrough) {
            System.out.println("[demo] RESULT: PASS");
        } else {
            System.out.println("[demo] RESULT: FAIL");
            System.exit(1);
        }
    }
}
