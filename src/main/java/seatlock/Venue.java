package seatlock;

import jakarta.persistence.*;
import lombok.*;
import org.springframework.data.jpa.repository.JpaRepository;
import java.util.List;

@Entity
@Table(name="venues")
@Getter @NoArgsConstructor(access=AccessLevel.PROTECTED)
class Venue {
    @Id @GeneratedValue(strategy=GenerationType.IDENTITY)
    private Long id;
    private String name;
    private String city;
    @Column(name="rows_count") private int rows;
    @Column(name="cols_count") private int cols;
    @Column(name="owner_id") private long ownerId;

    Venue(String name, String city, int rows, int cols, long ownerId) {
        this.name = name;
        this.city = city;
        this.rows = rows;
        this.cols = cols;
        this.ownerId = ownerId;
    }
}

interface Venues extends JpaRepository<Venue, Long> {
    List<Venue> findByOwnerIdOrderById(long ownerId);
}
