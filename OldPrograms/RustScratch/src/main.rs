// scratch project

//fn main() {
    //let s1 = String::from("hello");
    //let s2 = s1.clone();

    //println!("{} {}, world!", s1, s2)
//}

//fn main() {
    //let s1 = String::from("hello");

    //let (s2, len) = calculate_length(s1);

    //println!("The length of '{}' is {}.", s2, len);
//}

//fn calculate_length(s: String) -> (String, usize) {
    //let length = s.len(); // len() returns the length of a String

    //(s, length)
//}

fn main() {
    let s1 = String::from("hello");

    let len = calculate_length(&s1);

    println!("The length of '{}' is {}.", s1, len);
}

fn calculate_length(s: &String) -> usize {
    s.len()
}
