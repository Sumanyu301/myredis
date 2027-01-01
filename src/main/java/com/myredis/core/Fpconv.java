package com.myredis.core;

import java.math.BigInteger;

final class Fpconv {

    private static final int POWER_COUNT = 87;
    private static final int POWER_STEP = 8;
    private static final int FIRST_POWER = -348;
    private static final int EXP_MAX = -32;
    private static final int EXP_MIN = -60;
    private static final long FRACTION_MASK = 0x000FFFFFFFFFFFFFL;
    private static final long EXPONENT_MASK = 0x7FF0000000000000L;
    private static final long HIDDEN_BIT = 0x0010000000000000L;
    private static final int EXPONENT_BIAS = 1023 + 52;
    private static final double ONE_LOG_TEN = 0.30102999566398114;
    private static final long[] POWER_FRACTIONS = new long[POWER_COUNT];
    private static final int[] POWER_EXPONENTS = new int[POWER_COUNT];
    private static final long[] TENS = new long[20];

    static {
        for (int i = 0; i < POWER_COUNT; i++) {
            cachePowerOfTen(i, FIRST_POWER + i * POWER_STEP);
        }
        long ten = 1;
        for (int i = 19; i >= 0; i--) {
            TENS[i] = ten;
            ten *= 10;
        }
    }

    private record Fp(long frac, int exp) {
    }

    private Fpconv() {
    }

    static String dtoa(double value) {
        String sign = Double.doubleToRawLongBits(value) < 0 ? "-" : "";
        double magnitude = Math.abs(value);
        if (magnitude == 0) {
            return sign + "0";
        }
        if (Double.isInfinite(magnitude)) {
            return sign + "inf";
        }
        if (Double.isNaN(value)) {
            return "nan";
        }
        char[] digits = new char[18];
        int[] k = new int[1];
        int count = grisu2(magnitude, digits, k);
        return sign + emitDigits(digits, count, k[0], !sign.isEmpty());
    }

    static long[] cachedPower(int index) {
        return new long[]{POWER_FRACTIONS[index], POWER_EXPONENTS[index]};
    }

    private static void cachePowerOfTen(int index, int power) {
        BigInteger ten = BigInteger.TEN.pow(Math.abs(power));
        BigInteger fraction;
        int exponent;
        if (power >= 0) {
            exponent = ten.bitLength() - 64;
            fraction = exponent > 0 ? roundedDivide(ten, BigInteger.ONE.shiftLeft(exponent)) : ten.shiftLeft(-exponent);
        } else {
            int shift = 63 + ten.bitLength();
            BigInteger quotient = BigInteger.ONE.shiftLeft(shift).divide(ten);
            while (quotient.bitLength() > 64) {
                shift--;
                quotient = BigInteger.ONE.shiftLeft(shift).divide(ten);
            }
            while (quotient.bitLength() < 64) {
                shift++;
                quotient = BigInteger.ONE.shiftLeft(shift).divide(ten);
            }
            fraction = roundedDivide(BigInteger.ONE.shiftLeft(shift), ten);
            exponent = -shift;
        }
        POWER_FRACTIONS[index] = fraction.longValue();
        POWER_EXPONENTS[index] = exponent;
    }

    private static BigInteger roundedDivide(BigInteger dividend, BigInteger divisor) {
        return dividend.add(divisor.shiftRight(1)).divide(divisor);
    }

    private static int grisu2(double value, char[] digits, int[] k) {
        Fp w = buildFp(value);
        Fp[] boundaries = normalizedBoundaries(w);
        Fp lower = boundaries[0];
        Fp upper = boundaries[1];
        w = normalize(w);
        int index = cachedPowerIndex(upper.exp());
        Fp power = new Fp(POWER_FRACTIONS[index], POWER_EXPONENTS[index]);
        w = multiply(w, power);
        upper = multiply(upper, power);
        lower = multiply(lower, power);
        lower = new Fp(lower.frac() + 1, lower.exp());
        upper = new Fp(upper.frac() - 1, upper.exp());
        k[0] = -(FIRST_POWER + index * POWER_STEP);
        return generateDigits(w, upper, lower, digits, k);
    }

    private static Fp buildFp(double value) {
        long bits = Double.doubleToRawLongBits(value);
        long frac = bits & FRACTION_MASK;
        int exp = (int) ((bits & EXPONENT_MASK) >>> 52);
        if (exp != 0) {
            return new Fp(frac + HIDDEN_BIT, exp - EXPONENT_BIAS);
        }
        return new Fp(frac, -EXPONENT_BIAS + 1);
    }

    private static Fp normalize(Fp fp) {
        long frac = fp.frac();
        int exp = fp.exp();
        while ((frac & HIDDEN_BIT) == 0) {
            frac <<= 1;
            exp--;
        }
        int shift = 64 - 52 - 1;
        return new Fp(frac << shift, exp - shift);
    }

    private static Fp[] normalizedBoundaries(Fp fp) {
        long upperFrac = (fp.frac() << 1) + 1;
        int upperExp = fp.exp() - 1;
        while ((upperFrac & (HIDDEN_BIT << 1)) == 0) {
            upperFrac <<= 1;
            upperExp--;
        }
        int upperShift = 64 - 52 - 2;
        upperFrac <<= upperShift;
        upperExp -= upperShift;
        int lowerShift = fp.frac() == HIDDEN_BIT ? 2 : 1;
        long lowerFrac = (fp.frac() << lowerShift) - 1;
        int lowerExp = fp.exp() - lowerShift;
        lowerFrac <<= lowerExp - upperExp;
        return new Fp[]{new Fp(lowerFrac, upperExp), new Fp(upperFrac, upperExp)};
    }

    private static Fp multiply(Fp a, Fp b) {
        long lowMask = 0xFFFFFFFFL;
        long ahBl = (a.frac() >>> 32) * (b.frac() & lowMask);
        long alBh = (a.frac() & lowMask) * (b.frac() >>> 32);
        long alBl = (a.frac() & lowMask) * (b.frac() & lowMask);
        long ahBh = (a.frac() >>> 32) * (b.frac() >>> 32);
        long tmp = (ahBl & lowMask) + (alBh & lowMask) + (alBl >>> 32);
        tmp += 1L << 31;
        return new Fp(ahBh + (ahBl >>> 32) + (alBh >>> 32) + (tmp >>> 32), a.exp() + b.exp() + 64);
    }

    private static int cachedPowerIndex(int exp) {
        int approx = (int) (-(exp + POWER_COUNT) * ONE_LOG_TEN);
        int index = (approx - FIRST_POWER) / POWER_STEP;
        while (true) {
            int current = exp + POWER_EXPONENTS[index] + 64;
            if (current < EXP_MIN) {
                index++;
            } else if (current > EXP_MAX) {
                index--;
            } else {
                return index;
            }
        }
    }

    private static int generateDigits(Fp w, Fp upper, Fp lower, char[] digits, int[] k) {
        long wfrac = upper.frac() - w.frac();
        long delta = upper.frac() - lower.frac();
        int shift = -upper.exp();
        long one = 1L << shift;
        long part1 = upper.frac() >>> shift;
        long part2 = upper.frac() & (one - 1);
        int count = 0;
        int kappa = 10;
        for (int divisorIndex = 10; kappa > 0; divisorIndex++) {
            long divisor = TENS[divisorIndex];
            long digit = part1 / divisor;
            if (digit != 0 || count != 0) {
                digits[count++] = (char) ('0' + digit);
            }
            part1 -= digit * divisor;
            kappa--;
            long remainder = (part1 << shift) + part2;
            if (Long.compareUnsigned(remainder, delta) <= 0) {
                k[0] += kappa;
                roundDigit(digits, count, delta, remainder, divisor << shift, wfrac);
                return count;
            }
        }
        int unit = 18;
        while (true) {
            part2 *= 10;
            delta *= 10;
            kappa--;
            long digit = part2 >>> shift;
            if (digit != 0 || count != 0) {
                digits[count++] = (char) ('0' + digit);
            }
            part2 &= one - 1;
            if (Long.compareUnsigned(part2, delta) < 0) {
                k[0] += kappa;
                roundDigit(digits, count, delta, part2, one, wfrac * TENS[unit]);
                return count;
            }
            unit--;
        }
    }

    private static void roundDigit(char[] digits, int count, long delta, long remainder, long kappa, long frac) {
        while (Long.compareUnsigned(remainder, frac) < 0
                && Long.compareUnsigned(delta - remainder, kappa) >= 0
                && (Long.compareUnsigned(remainder + kappa, frac) < 0
                || Long.compareUnsigned(frac - remainder, remainder + kappa - frac) > 0)) {
            digits[count - 1]--;
            remainder += kappa;
        }
    }

    private static String emitDigits(char[] digits, int count, int k, boolean negative) {
        int exponent = Math.abs(k + count - 1);
        String all = new String(digits, 0, count);
        if (k >= 0 && exponent < count + 7) {
            return all + "0".repeat(k);
        }
        if (k < 0 && (k > -7 || exponent < 4)) {
            int point = count + k;
            if (point <= 0) {
                return "0." + "0".repeat(-point) + all;
            }
            return all.substring(0, point) + "." + all.substring(point);
        }
        int kept = Math.min(count, 18 - (negative ? 1 : 0));
        StringBuilder out = new StringBuilder();
        out.append(digits[0]);
        if (kept > 1) {
            out.append('.').append(digits, 1, kept - 1);
        }
        out.append('e').append(k + count - 1 < 0 ? '-' : '+');
        int cent = 0;
        if (exponent > 99) {
            cent = exponent / 100;
            out.append((char) ('0' + cent));
            exponent -= cent * 100;
        }
        if (exponent > 9) {
            int dec = exponent / 10;
            out.append((char) ('0' + dec));
            exponent -= dec * 10;
        } else if (cent != 0) {
            out.append('0');
        }
        out.append((char) ('0' + exponent % 10));
        return out.toString();
    }
}
