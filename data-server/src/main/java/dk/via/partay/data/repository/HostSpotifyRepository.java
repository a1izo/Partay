package dk.via.partay.data.repository;

import dk.via.partay.data.entity.HostSpotifyEntity;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;

@Repository
public interface HostSpotifyRepository extends JpaRepository<HostSpotifyEntity, Long> {
}
