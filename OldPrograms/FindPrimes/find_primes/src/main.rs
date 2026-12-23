use std::time::Instant;
//use utils::num_format::{Buffer, Locale};

fn main() {
	let mut primes: Vec<usize> = Vec::new();
	primes.push(2);
	primes.push(3);
	primes.push(5);
	primes.push(7);
	primes.push(9);
	
	let mut test_number: usize = 11;
	
	let start = Instant::now();
	
	const INITIAL_SEARCH_SIZE: usize = 100000;
	
	while test_number <= INITIAL_SEARCH_SIZE{
		if check_if_prime(test_number,&primes){
			primes.push(test_number);
		}
		test_number += 1;
	}
	
	let elapsed = start.elapsed();
	
	println!("Find primes to {}: Elapsed time: {} ms. Found {} primes. (Largest is {})", INITIAL_SEARCH_SIZE, elapsed.as_millis(), primes.len(), primes[primes.len()-1]);
	
	loop{
		let start = Instant::now();
		
		//Optimisation - remove primes 2 and 5 (as read-sieve only looks at numbers ending in digits 1,3,7,9
		primes.retain(|x| *x != 2);
		primes.retain(|x| *x != 5);
		
		let mut sieve = Vec::new();
		const SIEVE_SIZE: usize = 100000000;
		const TENTH_SIEVE_SIZE:usize = SIEVE_SIZE / 10;
		sieve.resize(SIEVE_SIZE, 0u8);

		let start_test_number = test_number;
		let end_test_number = test_number + SIEVE_SIZE;
		let max_prime_factor = (end_test_number as f64).sqrt() as usize;

		let mut num_prime_factors:usize = 0;
		let mut found:bool = false;
		while !found {
			if primes[num_prime_factors]<=max_prime_factor{
				num_prime_factors += 1;
			}
			else{
				found = true;
			}
		}

		let start_prime_range: usize = 0;
		let end_prime_range: usize = num_prime_factors;
		//println!("Checking to prime index {} = {}",num_prime_factors,max_prime_factor);

		build_sieve(&mut sieve, &primes, start_prime_range, end_prime_range, start_test_number, SIEVE_SIZE);
		let build_sieve_elapsed = start.elapsed();
		let start = Instant::now();
		
		read_sieve(TENTH_SIEVE_SIZE, &sieve, &mut primes, test_number);
		let read_sieve_elapsed = start.elapsed();
		
		println!("Build sieve: {} ms, Read sieve: {} ms. Found {} primes. (Largest is {})", build_sieve_elapsed.as_millis(), read_sieve_elapsed.as_millis(), primes.len().to_formatted_string(&Locale::en), primes[primes.len()-1].to_formatted_string(&Locale::en));
		
		test_number += SIEVE_SIZE;
	}
}


fn check_if_prime(number: usize, primes: &Vec<usize>) -> bool{
	let mut return_value: bool = true;
    let max_prime = (number as f64).sqrt() as usize;
    for prime in primes.iter(){
        if *prime > max_prime{
            break;
		}
        if number % *prime == 0{
            return_value = false;
			break;
		}
	}
	return_value
}

//start_range and end_range are there to support multi-threaded invocations, where the work to pupulate the sieve is spread across async tasks
//for single-threaded operation, use:
//	start_range = 0
//	end_range = sieve_size
fn build_sieve(sieve: &mut Vec<u8>,primes: &Vec<usize>,start_prime_range: usize,end_prime_range: usize,start_test_number: usize,sieve_size: usize){
    let mut i_prime: usize = start_prime_range;
    while i_prime < end_prime_range{
        let prime: usize = primes[i_prime];

        let modulo: usize = start_test_number % prime;
		let mut sieve_index: usize;
        if modulo == 0{
            sieve_index = 0
		}
        else{
            sieve_index = prime - modulo;
		}
        
        while sieve_index < sieve_size{
            sieve[sieve_index] = 1;
            sieve_index += prime;
		}

        i_prime += 1
	}
}

fn read_sieve(tenth_sieve_size: usize, sieve: &Vec<u8>, primes: &mut Vec<usize>, start_test_number: usize){
	const INCREMENTS: [usize; 4] = [2, 4, 2, 2];
    let mut i: usize = 0;
    for _x in 1..tenth_sieve_size{
        for increment in INCREMENTS{
            if sieve[i] == 0{
                primes.push(start_test_number + i);
				//println!("Found prime: {}",start_test_number + i);
			}
            i += increment;
		}
	}
}