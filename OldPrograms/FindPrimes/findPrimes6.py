import datetime
import json
import math
import os
import pathlib
import sys
import threading
import time


# -------------
# Functions
# -------------

def checkIfPrime(number, primes):
    sqrt = math.sqrt(number)
    for prime in primes:
        if prime > sqrt:
            break
        if number % prime == 0:
            return False
    return True

def save_file_thread_function(array, folder,filename):
    #print('save_file_thread_function start',filename)
    with open(folder + '/' + filename, 'w') as filehandle:
        json.dump(array, filehandle)
    #print('save_file_thread_function finish',filename)
    list_of_files = os.listdir(folder)
    full_path = [folder + '/{0}'.format(x) for x in list_of_files]

    while len(list_of_files) > 25:
        try:
            oldest_file = min(full_path, key=os.path.getctime)
            os.remove(oldest_file)
        except OSError as err:
            #print("OS error: {0}".format(err))
            #file probably locked for writing
            list_of_files = os.listdir(folder)
            full_path = [folder + '/{0}'.format(x) for x in list_of_files]
            continue

def build_sieve_thread_function(sieve,primes,startRange,endRange,startTestNumber,sieveSize):
    # build sieve
    iPrime = startRange
    while iPrime < endRange:
        prime = primes[iPrime]

        modulo = startTestNumber % prime
        if modulo == 0:
            sieveIndex = 0
        else:
            sieveIndex = prime - modulo
        
        while sieveIndex < sieveSize:
            sieve[sieveIndex] = 1
            sieveIndex += prime

        iPrime += 1
        
def read_sieve(tenthSieveSize,increments,sieve,primes,startTestNumber):
    i = 0
    for x in range(tenthSieveSize):
        for increment in increments:
            if sieve[i] == 0:
                primes.append(startTestNumber + i)
            i += increment

def generate_primes(count, primes, testNumber,increments):
    i = 0
    while i < count:
        i = i + 1
        for increment in increments:
            if checkIfPrime(testNumber, primes):
                primes.append(testNumber)
            testNumber = testNumber + increment
    return testNumber


# -------------
# Main Program
# -------------

def main():
    args = sys.argv[1:]
    
    mode = 'unknown'
    if len(args) == 0:
        mode = 'start'
    elif len(args) == 1:
        filename = args[0]
        filepath = 'data/' + filename

        file = pathlib.Path(filepath)
        if file.is_file():
            mode = 'loadAndResume'

    increments = [2,4,2,2]
    primes = []
    
    # start clean
    if mode == 'start':
        print(1)
        print(2)
        
        testNumber = 11
        primes.append(3)
        #primes.append(5)     #read-sieve omits 5th numbers so can skip this search
        primes.append(7)
        primes.append(9)
        
        testNumber = generate_primes(10000,primes,testNumber,increments)
        
        print(datetime.datetime.now().strftime("%Y-%m-%d %H:%M:%S"), "@ {:,}".format(testNumber), " found: {:,}".format(len(primes)), len(primes)/testNumber, "last: {:,}".format(primes[len(primes)-1]))

    # resume from last run
    elif mode == 'loadAndResume':
        #deserialise primes
        print('loading: ', filepath)
        with open(filepath, 'r') as filehandle:
            primes = json.load(filehandle)
        testNumber = primes[len(primes)-1]+1
        
        print('primes data loaded')
        
        if 5 in primes:
            primes.remove(5)    #read-sieve omits 5th numbers so can skip this search
            print('removed 5 from primes as optimisation')

        print('loaded ' + str(len(primes)) + ' primes. Next testNumber =', testNumber)

    # exit
    else:
        print('Arguments not understood:',args)
        quit()
    
    maxThreadCount = 4
    sieveSize = 10000000
    tenthSieveSize = sieveSize // 10
    
    while True:
        t= time.time()
        sieve = bytearray(sieveSize)
        t1 = time.time()-t
        startTestNumber = testNumber
        endTestNumber = testNumber + sieveSize
        maxPrimeFactor = math.sqrt(endTestNumber)
        numPrimeFactors = sum(1 for i in primes if i <= maxPrimeFactor)
        
        if maxThreadCount  == 1:
            threadsCount = 1
            build_sieve_thread_function(sieve,primes,0,numPrimeFactors,startTestNumber,sieveSize)
        else:
            # start threads to build sieve
            threads = list()
            threadsCount = 0
            numPrimeFactorsPerThread = int(numPrimeFactors // maxThreadCount)
            while threadsCount < maxThreadCount:
                startRange = threadsCount * numPrimeFactorsPerThread
                endRange = startRange + numPrimeFactorsPerThread
                if(threadsCount == (maxThreadCount-1)):
                    endRange = len(primes) - startRange
                
                thread = threading.Thread(target=build_sieve_thread_function, args=(sieve,primes,startRange,endRange,startTestNumber,sieveSize))
                thread.start()
                threads.append(thread)
                threadsCount += 1
            
            # wait for threads to build sieve
            for thread in threads:
                thread.join()
        
        t2=time.time()-t-t1
        
        # Threads limited to between 1 and 5, otherwise 1 per every 300 seconds
        # maxThreadCount = min(max(1,int(t2//300)),5)
        
        oldPrimeCount = len(primes)
        # read sieve
        read_sieve(tenthSieveSize,increments,sieve,primes,startTestNumber)
    
        t3=time.time()-t-t1-t2
    
        filename = 'primes-' + datetime.datetime.now().strftime("%Y%m%d_%H%M%S") + '.txt'
        thread = threading.Thread(target=save_file_thread_function, args=(primes,'primes',filename))
        thread.start()
        # added 1 to len(primes) as artificially removed '5'
        print(datetime.datetime.now().strftime("%Y-%m-%d %H:%M:%S"),threadsCount,maxThreadCount, time.time() - t,t2,t3, "@ {:,}".format(endTestNumber), " found: {:,}".format(len(primes)+1), " new: {:,}".format(len(primes)-oldPrimeCount), (len(primes)+1)/testNumber, "last: {:,}".format(primes[len(primes)-1]))
    
        testNumber += sieveSize

# -------------
# Run Main
# -------------
        
main()