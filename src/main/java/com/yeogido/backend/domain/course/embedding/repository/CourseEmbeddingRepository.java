package com.yeogido.backend.domain.course.embedding.repository;

import com.yeogido.backend.domain.course.embedding.entity.CourseEmbedding;
import org.springframework.data.jpa.repository.JpaRepository;

public interface CourseEmbeddingRepository extends JpaRepository<CourseEmbedding, Long> {
}
