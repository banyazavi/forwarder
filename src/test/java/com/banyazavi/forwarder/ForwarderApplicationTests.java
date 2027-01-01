package com.banyazavi.forwarder;

import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;

@SpringBootTest(properties = "forwarder.target-host=http://localhost")
class ForwarderApplicationTests {

	@Test
	void contextLoads() {
	}

}
