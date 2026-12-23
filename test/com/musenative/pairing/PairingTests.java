package com.musenative.pairing;

/** Runs every pairing test; exits nonzero on any failure. */
public final class PairingTests {
    public static void main(String[] args) throws Exception {
        FramingTest.main(args);
        PairingVectorTest.main(args);
        TokenProofVectorTest.main(args);
        PairingSessionTest.main(args);
        LoopbackPairingTest.main(args);
        StoreAndRefreshTest.main(args);
        System.out.println(TestSupport.checks + " checks, " + TestSupport.failures + " failed");
        if (TestSupport.failures != 0 || TestSupport.checks == 0) System.exit(1);
        System.out.println("ALL PAIRING TESTS PASSED");
    }
}
