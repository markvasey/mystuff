#include <iostream>
#include <vector>
#include <iterator> // std::size
#include <cmath>
using namespace std;

bool checkPrimeNumber(int);
bool checkPrimeNumber(int n, std::vector< int > &primes);

int main() {
	std::vector< int > primes;
	
	primes.push_back(3);
	primes.push_back(7);
	primes.push_back(9);
    
	for (int testNumber = 11; testNumber < 100000; ++testNumber)
    {
		if (checkPrimeNumber(testNumber, primes))
		{
			//cout << testNumber << " is a prime number.\n";
			primes.push_back(testNumber);
		}
	}
	cout << "\nfound: " << primes.size() << " prime numbers.\n";
    return 0;
	
}

bool checkPrimeNumber(int n) {
    bool isPrime = true;

    // 0 and 1 are not prime numbers
    if (n == 0 || n == 1) {
        isPrime = false;
    }
    else {
        for (int i = 2; i <= n / 2; ++i) {
            if (n % i == 0) {
                isPrime = false;
                break;
            }
        }
    }
    return isPrime;
}

bool checkPrimeNumber(int n, std::vector< int > &primes) {
	bool isPrime = true;
	float sqrtn = sqrt(n);
    for(auto it = std::begin(primes); it != std::end(primes); ++it) {
        if(*it > sqrtn){
			break;
		}
        if (n % *it == 0) {
            isPrime = false;
            break;
        }
    }
    return isPrime;
}